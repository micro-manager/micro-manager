#!/usr/bin/env python3
"""Cross-language conformance check for Micro-Manager's OME-Zarr and OME-BigTIFF saving.

Reads the fixture datasets written by OMEVerificationFixtureTest (mmstudio tests) with
software that shares no code with Micro-Manager -- zarr-python, tifffile, the OME-NGFF
validator ome-zarr-models and the reader ome-zarr-py -- and asserts that they are what
another program expects to find: valid metadata, the right layout on disk, axes, shapes, data
types, calibration, channel names and exact pixel values.

Usage, from the directory of this script (see README.md):
    uv run verify_ome_fixtures.py [fixture-directory]

Without an argument, build/ome-fixtures is looked for in the current directory, the root of
the repository and mmstudio. The test writes to build/ome-fixtures in its working directory,
or to the directory given to it with -Dmm.ome.fixtures=...

Requires: zarr >= 3.0, tifffile, numpy, ome-zarr-models, ome-zarr (declared in
pyproject.toml).

A check that does not hold is reported as FAIL, and the script then exits with status 1.

The datasets pass when written with MM-OME-Zarr-Storage and MM-OME-BigTiff-Storage 0.3.0 or
later. Version 0.2.0 of these libraries fails the checks on the validity of the OME-Zarr
metadata, on PhysicalSizeZ and TimeIncrement, and on the OME-XML of RGB files.

Sizes, metadata values and the pixel formula mirror OMEVerificationFixtureTest; keep the two
in step.
"""
import json
import logging
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

import numpy as np
import tifffile
import zarr
from ome_zarr.io import parse_url
from ome_zarr.reader import Reader
from ome_zarr_models.v05.bioformats2raw import BioFormats2Raw
from ome_zarr_models.v05.image import Image

W, H = 96, 64
SIZE_T, SIZE_C, SIZE_Z = 2, 2, 3
NUM_POSITIONS = 3
PIXEL_SIZE_UM = 0.325
Z_STEP_UM = 0.5
INTERVAL_S = 2.0
BIT_DEPTH = 12
CHANNEL_NAMES = ["DAPI", "FITC"]
MARKER_KEY = "MicroManagerDatastoreStorage"
OME_NS = {"ome": "http://www.openmicroscopy.org/Schemas/OME/2016-06"}

failures = []


def check(cond, msg):
    if cond:
        print("  ok:", msg)
    else:
        print("  FAIL:", msg)
        failures.append(msg)
    return cond


def expected_plane(p, t, c, z, dtype=np.uint16):
    y, x = np.mgrid[0:H, 0:W]
    return (x + y + 1000 * p + 100 * t + 10 * c + z).astype(dtype)


def expected_float_plane(t):
    y, x = np.mgrid[0:H, 0:W]
    return (0.5 * x - 0.25 * y + 1000.5 * t).astype(np.float32)


def close(a, b):
    return abs(a - b) < 1e-9


def check_sidecar(store_dir, num_images, calibrated):
    """The per-image metadata that Micro-Manager needs to reopen the dataset."""
    lines = (store_dir / "ome-metadata.ndjson").read_text().splitlines()
    check(len(lines) == num_images,
          f"per-image metadata has {num_images} entries (got {len(lines)})")
    first = json.loads(lines[0])
    check(set(first) >= {"axes", "meta"}, "per-image metadata entry has axes and metadata")
    if calibrated:
        check(close(first["meta"].get("PixelSizeUm", 0), PIXEL_SIZE_UM)
              and first["meta"].get("BitDepth") == BIT_DEPTH,
              "per-image metadata carries Micro-Manager's pixel size and bit depth")


# ------------------------------------------------------------------------------------------
# OME-Zarr
# ------------------------------------------------------------------------------------------

def zarr_store_dir(root, name):
    store = root / name / f"{name}.ome.zarr"
    check(store.is_dir(), f"dataset directory contains {store.name}")
    return store


def ome_metadata(group_dir):
    """The OME-NGFF metadata of a group.

    OME-NGFF 0.5 keeps it under the "ome" attribute. MM-OME-Zarr-Storage up to 0.2.0 wrote it
    directly into the attributes; that is read too, so that the other checks still say
    something about such a dataset (the validator reports it as not valid).
    """
    attrs = json.loads((group_dir / "zarr.json").read_text()).get("attributes", {})
    return attrs.get("ome", attrs)


def validation_error(model, group_dir):
    """None when ome-zarr-models accepts the group as this kind of OME-NGFF 0.5 group."""
    try:
        model.from_zarr(zarr.open_group(str(group_dir), mode="r"))
        return None
    except Exception as e:  # pydantic's ValidationError, or ValueError from the model
        lines = [line.strip() for line in str(e).splitlines() if line.strip()]
        return " / ".join(lines[:3])[:300]


def zarr_root_attributes(store):
    root_json = json.loads((store / "zarr.json").read_text())
    check(root_json.get("zarr_format") == 3 and root_json.get("node_type") == "group",
          "root is a Zarr version 3 group")
    mm = root_json.get("attributes", {}).get("micro-manager", {})
    check(MARKER_KEY in mm.get("custom", {}),
          "marked as written by Micro-Manager's Datastore storage")
    return ome_metadata(store), mm


def check_zarr_image(group_dir, attrs, p, calibrated, shape, dtype):
    """One OME-Zarr image: the root for a single position, else the group of a position."""
    multiscales = attrs.get("multiscales")
    if not check(isinstance(multiscales, list) and len(multiscales) == 1,
                 "image has one multiscales entry"):
        return
    ms = multiscales[0]
    axes = ms["axes"]
    names = [a["name"] for a in axes]
    check(names == ["time", "channel", "z", "y", "x"], f"axes are time,channel,z,y,x ({names})")
    check([a.get("type") for a in axes] == ["time", "channel", "space", "space", "space"],
          "axis types are time,channel,space,space,space")
    check(axes[3].get("unit") == "micrometer" and axes[4].get("unit") == "micrometer",
          "y and x are in micrometer")

    datasets = ms["datasets"]
    check(len(datasets) == 1 and datasets[0]["path"] == "0",
          "one resolution level, at path 0 (no pyramid)")
    scale = datasets[0]["coordinateTransformations"][0]["scale"]
    if calibrated:
        check(axes[0].get("unit") == "second" and axes[2].get("unit") == "micrometer",
              "time is in second and z in micrometer")
        check(close(scale[0], INTERVAL_S), f"time scale is the interval, {INTERVAL_S} s")
        check(close(scale[2], Z_STEP_UM), f"z scale is the z step, {Z_STEP_UM} um")
        check(close(scale[3], PIXEL_SIZE_UM) and close(scale[4], PIXEL_SIZE_UM),
              f"y and x scale are the pixel size, {PIXEL_SIZE_UM} um")
        labels = [c["label"] for c in attrs.get("omero", {}).get("channels", [])]
        check(labels == CHANNEL_NAMES, f"omero channel labels are {CHANNEL_NAMES} ({labels})")

    error = validation_error(Image, group_dir)
    check(error is None, "the validator (ome-zarr-models) accepts the image as OME-NGFF 0.5"
          + (f" ({error})" if error else ""))

    # ome-zarr-py is the reader behind napari's OME-Zarr plugin.
    nodes = [n for n in Reader(parse_url(str(group_dir), mode="r"))() if n.data]
    check(len(nodes) == 1 and tuple(nodes[0].data[0].shape) == shape
          and [a["name"] for a in nodes[0].metadata.get("axes", [])] == names,
          "ome-zarr-py reads it as one image with the same shape and axes")

    arr = zarr.open_array(store=str(group_dir / "0"), mode="r")
    check(tuple(arr.shape) == shape, f"array shape is {shape} (got {tuple(arr.shape)})")
    check(str(arr.dtype) == np.dtype(dtype).name, f"array data type is {np.dtype(dtype).name}")
    data = arr[:]
    if np.dtype(dtype) == np.float32:
        expected = lambda t, c, z: expected_float_plane(t)  # noqa: E731
    else:
        expected = lambda t, c, z: expected_plane(p, t, c, z, dtype)  # noqa: E731
    wrong = [(t, c, z)
             for t in range(shape[0]) for c in range(shape[1]) for z in range(shape[2])
             if not np.array_equal(data[t, c, z], expected(t, c, z))]
    check(not wrong, f"all {shape[0] * shape[1] * shape[2]} planes have the expected pixels"
          + (f" (wrong at t,c,z = {wrong[:5]})" if wrong else ""))


def verify_zarr_single(root):
    print("\nOME-Zarr, single position:")
    store = zarr_store_dir(root, "zarr-single")
    attrs, mm = zarr_root_attributes(store)
    check(mm.get("summary", {}).get("ChNames") == CHANNEL_NAMES,
          "Micro-Manager summary metadata are stored")
    check("bioformats2raw.layout" not in attrs, "single-position layout: the root is the image")
    check_zarr_image(store, attrs, 0, True, (SIZE_T, SIZE_C, SIZE_Z, H, W), np.uint16)
    check_sidecar(store, SIZE_T * SIZE_C * SIZE_Z, True)


def verify_zarr_multi(root):
    print("\nOME-Zarr, multiple positions:")
    store = zarr_store_dir(root, "zarr-multi")
    attrs, _ = zarr_root_attributes(store)
    check(attrs.get("bioformats2raw.layout") == 3,
          "multi-position layout: bioformats2raw.layout == 3")
    positions = [str(p) for p in range(NUM_POSITIONS)]
    groups = sorted(d.name for d in store.iterdir() if d.is_dir() and d.name.isdigit())
    check(groups == positions, f"one image group per position ({groups})")
    error = validation_error(BioFormats2Raw, store)
    check(error is None, "the validator (ome-zarr-models) accepts the root as an OME-NGFF "
          "0.5 bioformats2raw container" + (f" ({error})" if error else ""))
    series_file = store / "OME" / "zarr.json"
    series = ome_metadata(store / "OME").get("series") if series_file.is_file() else None
    check(series == positions,
          f"the OME group lists the positions as series (got {series})")
    for p in range(NUM_POSITIONS):
        print(f"  position {p}:")
        group_attrs = ome_metadata(store / str(p))
        check_zarr_image(store / str(p), group_attrs, p, True,
                         (SIZE_T, SIZE_C, SIZE_Z, H, W), np.uint16)
    check_sidecar(store, NUM_POSITIONS * SIZE_T * SIZE_C * SIZE_Z, True)


def verify_zarr_gray8(root):
    print("\nOME-Zarr, single 8-bit image without summary metadata:")
    store = zarr_store_dir(root, "zarr-gray8")
    attrs, _ = zarr_root_attributes(store)
    check_zarr_image(store, attrs, 0, False, (1, 1, 1, H, W), np.uint8)
    check_sidecar(store, 1, False)


def verify_zarr_float32(root):
    print("\nOME-Zarr, 32-bit floating point time series:")
    store = zarr_store_dir(root, "zarr-float32")
    attrs, _ = zarr_root_attributes(store)
    check_zarr_image(store, attrs, 0, False, (SIZE_T, 1, 1, H, W), np.float32)
    check_sidecar(store, SIZE_T, False)


# ------------------------------------------------------------------------------------------
# OME-BigTIFF
# ------------------------------------------------------------------------------------------

class WarningCollector(logging.Handler):
    """Collects what tifffile complains about while it interprets a file."""

    def __init__(self):
        super().__init__(logging.WARNING)
        self.messages = []

    def emit(self, record):
        self.messages.append(record.getMessage())


def bigtiff_store_dir(root, name):
    store = root / name / f"{name}.ome.tiff"
    check(store.is_dir(), f"dataset directory contains {store.name}")
    descriptor = json.loads((store / "mm-bigtiff.json").read_text())
    check(MARKER_KEY in descriptor.get("custom", {}),
          "marked as written by Micro-Manager's Datastore storage")
    return store


def open_tiff(path):
    """Opens a file and has tifffile interpret it, returning what it complained about."""
    collector = WarningCollector()
    logger = logging.getLogger("tifffile")
    logger.addHandler(collector)
    try:
        tif = tifffile.TiffFile(str(path))
        _ = tif.series
    finally:
        logger.removeHandler(collector)
    return tif, collector.messages


def pixels_element(tif):
    return ET.fromstring(tif.ome_metadata).find("ome:Image/ome:Pixels", OME_NS)


def check_gray16_tiff(path, image_name, p):
    if not check(path.is_file(), f"{path.name} exists"):
        return
    tif, warnings = open_tiff(path)
    with tif:
        check(tif.is_bigtiff, "file is BigTIFF")
        check(tif.is_ome, "file carries OME-XML")
        check(not warnings, "tifffile accepts the OME-XML without complaint"
              + (f" ({warnings[0]})" if warnings else ""))
        check(len(tif.series) == 1, "file holds one image series")
        series = tif.series[0]
        check(series.axes == "TCZYX", f"series axes are TCZYX (got {series.axes})")
        shape = (SIZE_T, SIZE_C, SIZE_Z, H, W)
        check(series.shape == shape, f"series shape is {shape} (got {series.shape})")
        check(series.dtype == np.uint16, "series data type is uint16")

        image = ET.fromstring(tif.ome_metadata).find("ome:Image", OME_NS)
        pixels = image.find("ome:Pixels", OME_NS)
        check(image.get("Name") == image_name, f"OME image name is {image_name}")
        check(pixels.get("SignificantBits") == str(BIT_DEPTH),
              f"OME SignificantBits is the camera bit depth, {BIT_DEPTH}")
        check(close(float(pixels.get("PhysicalSizeX", 0)), PIXEL_SIZE_UM)
              and close(float(pixels.get("PhysicalSizeY", 0)), PIXEL_SIZE_UM),
              f"OME PhysicalSizeX/Y are the pixel size, {PIXEL_SIZE_UM} um")
        names = [c.get("Name") for c in pixels.findall("ome:Channel", OME_NS)]
        check(names == CHANNEL_NAMES, f"OME channel names are {CHANNEL_NAMES} ({names})")
        check(close(float(pixels.get("PhysicalSizeZ", 0)), Z_STEP_UM),
              f"OME PhysicalSizeZ is the z step, {Z_STEP_UM} um "
              f"(got {pixels.get('PhysicalSizeZ')})")
        check(close(float(pixels.get("TimeIncrement", 0)), INTERVAL_S)
              and pixels.get("TimeIncrementUnit", "s") == "s",
              f"OME TimeIncrement is the interval, {INTERVAL_S} s "
              f"(got {pixels.get('TimeIncrement')})")

        page = tif.pages[0]
        pixels_per_cm = 1e4 / PIXEL_SIZE_UM
        check(int(page.resolutionunit) == 3
              and abs(page.resolution[0] - pixels_per_cm) < 0.01
              and abs(page.resolution[1] - pixels_per_cm) < 0.01,
              "TIFF resolution tags give the pixel size (as ImageJ reads it)")

        data = series.asarray()
        wrong = [(t, c, z)
                 for t in range(SIZE_T) for c in range(SIZE_C) for z in range(SIZE_Z)
                 if not np.array_equal(data[t, c, z], expected_plane(p, t, c, z))]
        check(not wrong, f"all {SIZE_T * SIZE_C * SIZE_Z} planes have the expected pixels"
              + (f" (wrong at t,c,z = {wrong[:5]})" if wrong else ""))


def verify_bigtiff_single(root):
    print("\nOME-BigTIFF, single position:")
    store = bigtiff_store_dir(root, "bigtiff-single")
    check_gray16_tiff(store / "bigtiff-single.ome.tif", "bigtiff-single", 0)
    check_sidecar(store, SIZE_T * SIZE_C * SIZE_Z, True)


def verify_bigtiff_multi(root):
    print("\nOME-BigTIFF, multiple positions:")
    store = bigtiff_store_dir(root, "bigtiff-multi")
    files = sorted(f.name for f in store.glob("*.ome.tif"))
    check(files == [f"bigtiff-multi_p{p}.ome.tif" for p in range(NUM_POSITIONS)],
          f"one file per position ({files})")
    for p in range(NUM_POSITIONS):
        print(f"  position {p}:")
        check_gray16_tiff(store / f"bigtiff-multi_p{p}.ome.tif", f"bigtiff-multi_p{p}", p)
    check_sidecar(store, NUM_POSITIONS * SIZE_T * SIZE_C * SIZE_Z, True)


def verify_bigtiff_gray8(root):
    print("\nOME-BigTIFF, single 8-bit image without summary metadata:")
    store = bigtiff_store_dir(root, "bigtiff-gray8")
    tif, warnings = open_tiff(store / "bigtiff-gray8.ome.tif")
    with tif:
        check(tif.is_bigtiff and tif.is_ome, "file is BigTIFF with OME-XML")
        check(not warnings, "tifffile accepts the OME-XML without complaint"
              + (f" ({warnings[0]})" if warnings else ""))
        data = np.squeeze(tif.series[0].asarray())
        check(data.shape == (H, W) and data.dtype == np.uint8,
              f"one {W} x {H} uint8 plane (got {data.shape} {data.dtype})")
        check(np.array_equal(data, expected_plane(0, 0, 0, 0, np.uint8)),
              "the plane has the expected pixels")
        pixels = pixels_element(tif)
        check(all(pixels.get(a) is None
                  for a in ("PhysicalSizeX", "PhysicalSizeZ", "TimeIncrement")),
              "no pixel size, z step or interval is claimed for uncalibrated data")
    check_sidecar(store, 1, False)


def verify_bigtiff_float32(root):
    print("\nOME-BigTIFF, 32-bit floating point time series:")
    store = bigtiff_store_dir(root, "bigtiff-float32")
    tif, warnings = open_tiff(store / "bigtiff-float32.ome.tif")
    with tif:
        check(tif.is_bigtiff and tif.is_ome, "file is BigTIFF with OME-XML")
        check(not warnings, "tifffile accepts the OME-XML without complaint"
              + (f" ({warnings[0]})" if warnings else ""))
        check(pixels_element(tif).get("Type") == "float", "OME pixel type is float")
        series = tif.series[0]
        data = np.squeeze(series.asarray())
        if check(data.shape == (SIZE_T, H, W) and data.dtype == np.float32
                 and series.axes.startswith("T"),
                 f"data are {SIZE_T} time points of {W} x {H} float32 "
                 f"(got {series.axes} {data.shape} {data.dtype})"):
            wrong = [t for t in range(SIZE_T)
                     if not np.array_equal(data[t], expected_float_plane(t))]
            check(not wrong, "the planes have the expected pixels, bit for bit"
                  + (f" (wrong at t = {wrong})" if wrong else ""))
    check_sidecar(store, SIZE_T, False)


def verify_bigtiff_rgb(root):
    print("\nOME-BigTIFF, RGB time series:")
    store = bigtiff_store_dir(root, "bigtiff-rgb")
    tif, warnings = open_tiff(store / "bigtiff-rgb.ome.tif")
    with tif:
        check(tif.is_bigtiff and tif.is_ome, "file is BigTIFF with OME-XML")
        page = tif.pages[0]
        check(int(page.photometric) == 2 and page.samplesperpixel == 3,
              "pages are RGB with 3 samples per pixel")
        pixels = pixels_element(tif)
        check(pixels.get("Interleaved") == "true"
              and pixels.find("ome:Channel", OME_NS).get("SamplesPerPixel") == "3",
              "OME-XML describes one interleaved channel of 3 samples")
        check(pixels.get("SizeC") == "3",
              f"OME SizeC counts the samples, 3 for RGB (got {pixels.get('SizeC')})")
        check(not warnings, "tifffile accepts the OME-XML without complaint"
              + (f" ({warnings[0]})" if warnings else ""))
        check(tif.series[0].axes == "TYXS",
              f"series axes are TYXS (got {tif.series[0].axes})")

        data = tif.series[0].asarray()
        if check(data.shape == (SIZE_T, H, W, 3) and data.dtype == np.uint8,
                 f"data are {SIZE_T} planes of {W} x {H} RGB (got {data.shape} {data.dtype})"):
            y, x = np.mgrid[0:H, 0:W]
            wrong = []
            for t in range(SIZE_T):
                expected = np.stack([x + y, y + 10 * t, x], axis=-1).astype(np.uint8)
                if not np.array_equal(data[t], expected):
                    wrong.append(t)
            check(not wrong, "red, green and blue are in the right order with the expected "
                  "pixels" + (f" (wrong at t = {wrong})" if wrong else ""))
    check_sidecar(store, SIZE_T, False)


# ------------------------------------------------------------------------------------------

def main():
    if len(sys.argv) > 1:
        candidates = [Path(sys.argv[1])]
    else:
        # The test writes relative to its working directory, which depends on how it is run.
        repository = Path(__file__).resolve().parents[4]
        candidates = [base / "build" / "ome-fixtures"
                      for base in (Path.cwd(), repository, repository / "mmstudio")]
    root = next((c for c in candidates if c.is_dir()), None)
    if root is None:
        print("FAIL: fixture directory not found; looked for:")
        for candidate in candidates:
            print("  ", candidate.resolve())
        print("Run OMEVerificationFixtureTest (mmstudio tests) first.")
        sys.exit(1)
    print(f"Verifying fixtures in {root.resolve()}")

    for verify in (verify_zarr_single, verify_zarr_multi, verify_zarr_gray8,
                   verify_zarr_float32,
                   verify_bigtiff_single, verify_bigtiff_multi, verify_bigtiff_gray8,
                   verify_bigtiff_float32, verify_bigtiff_rgb):
        try:
            verify(root)
        except Exception as e:  # a fixture that can not be read at all is a failure too
            check(False, f"{verify.__name__} could not read its fixture: {e!r}")

    print()
    if failures:
        print(f"{len(failures)} check(s) FAILED:")
        for failure in dict.fromkeys(failures):
            print("  -", failure)
        sys.exit(1)
    print("All checks passed.")


if __name__ == "__main__":
    main()
