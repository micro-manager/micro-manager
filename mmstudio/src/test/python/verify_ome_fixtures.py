#!/usr/bin/env python3
"""Cross-language conformance check for Micro-Manager's OME-Zarr and OME-BigTIFF saving.

Reads the fixture datasets written by OMEVerificationFixtureTest (mmstudio tests) with
software that shares no code with Micro-Manager -- zarr-python and tifffile -- and asserts
that they are what another program expects to find: the right layout on disk, axes, shapes,
data types, calibration, channel names and exact pixel values.

Usage, from the directory of this script (see README.md):
    uv run verify_ome_fixtures.py [fixture-directory]

Without an argument, build/ome-fixtures is looked for in the current directory, the root of
the repository and mmstudio. The test writes to build/ome-fixtures in its working directory,
or to the directory given to it with -Dmm.ome.fixtures=...

Requires: zarr >= 3.0, tifffile, numpy (declared in pyproject.toml).

Two kinds of result are reported:

  FAIL       the dataset is wrong. The script exits with status 1.
  KNOWN GAP  the dataset falls short of the specification, or lacks metadata it could
             carry, in a way that is known and that has to be fixed in the storage library
             rather than in Micro-Manager. Reported, but does not fail the run. When a gap
             has been closed the script says so; the check should then be made a normal one.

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
gaps = []


def check(cond, msg):
    if cond:
        print("  ok:", msg)
    else:
        print("  FAIL:", msg)
        failures.append(msg)
    return cond


def known_gap(cond, msg):
    if cond:
        print("  ok (gap closed, make this a normal check):", msg)
    else:
        print("  KNOWN GAP:", msg)
        gaps.append(msg)


def expected_plane(p, t, c, z, dtype=np.uint16):
    y, x = np.mgrid[0:H, 0:W]
    return (x + y + 1000 * p + 100 * t + 10 * c + z).astype(dtype)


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


def zarr_root_attributes(store):
    root_json = json.loads((store / "zarr.json").read_text())
    check(root_json.get("zarr_format") == 3 and root_json.get("node_type") == "group",
          "root is a Zarr version 3 group")
    attrs = root_json.get("attributes", {})
    known_gap("ome" in attrs,
              'OME-NGFF 0.5 puts its metadata under attributes["ome"]; it is written '
              "directly into the attributes (the 0.4 placement), so software that follows "
              "0.5 does not find it")
    mm = attrs.get("micro-manager", {})
    check(MARKER_KEY in mm.get("custom", {}),
          "marked as written by Micro-Manager's Datastore storage")
    return attrs, mm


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

    array_json = json.loads((group_dir / "0" / "zarr.json").read_text())
    known_gap(array_json.get("dimension_names") == names,
              "OME-NGFF 0.5 requires the array's dimension_names to match the axis names; "
              f"they are {array_json.get('dimension_names')}")

    arr = zarr.open_array(store=str(group_dir / "0"), mode="r")
    check(tuple(arr.shape) == shape, f"array shape is {shape} (got {tuple(arr.shape)})")
    check(str(arr.dtype) == np.dtype(dtype).name, f"array data type is {np.dtype(dtype).name}")
    data = arr[:]
    wrong = [(t, c, z)
             for t in range(shape[0]) for c in range(shape[1]) for z in range(shape[2])
             if not np.array_equal(data[t, c, z], expected_plane(p, t, c, z, dtype))]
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
    groups = sorted(d.name for d in store.iterdir() if d.is_dir())
    check(groups == [str(p) for p in range(NUM_POSITIONS)],
          f"one image group per position ({groups})")
    for p in range(NUM_POSITIONS):
        print(f"  position {p}:")
        group_attrs = json.loads((store / str(p) / "zarr.json").read_text())["attributes"]
        check_zarr_image(store / str(p), group_attrs, p, True,
                         (SIZE_T, SIZE_C, SIZE_Z, H, W), np.uint16)
    check_sidecar(store, NUM_POSITIONS * SIZE_T * SIZE_C * SIZE_Z, True)


def verify_zarr_gray8(root):
    print("\nOME-Zarr, single 8-bit image without summary metadata:")
    store = zarr_store_dir(root, "zarr-gray8")
    attrs, _ = zarr_root_attributes(store)
    check_zarr_image(store, attrs, 0, False, (1, 1, 1, H, W), np.uint8)
    check_sidecar(store, 1, False)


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
        known_gap(pixels.get("PhysicalSizeZ") is not None
                  and close(float(pixels.get("PhysicalSizeZ")), Z_STEP_UM),
                  f"OME PhysicalSizeZ should be the z step ({Z_STEP_UM} um); it is not written")
        known_gap(pixels.get("TimeIncrement") is not None,
                  f"OME TimeIncrement should be the interval ({INTERVAL_S} s); "
                  "it is not written")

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
        check(pixels_element(tif).get("PhysicalSizeX") is None,
              "no pixel size is claimed for uncalibrated data")
    check_sidecar(store, 1, False)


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
        known_gap(not warnings and pixels.get("SizeC") == "3",
                  "OME SizeC must count samples (3 for RGB) but is "
                  f"{pixels.get('SizeC')}; tifffile rejects the OME-XML of a file with more "
                  "than one RGB plane and falls back on reading it as a plain page sequence"
                  + (f" ({warnings[0]})" if warnings else ""))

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
                   verify_bigtiff_single, verify_bigtiff_multi, verify_bigtiff_gray8,
                   verify_bigtiff_rgb):
        try:
            verify(root)
        except Exception as e:  # a fixture that can not be read at all is a failure too
            check(False, f"{verify.__name__} could not read its fixture: {e!r}")

    print()
    if gaps:
        print(f"{len(set(gaps))} known gap(s), to be fixed in the storage libraries:")
        for gap in dict.fromkeys(gaps):
            print("  -", gap)
    if failures:
        print(f"{len(failures)} check(s) FAILED")
        sys.exit(1)
    print("All checks passed.")


if __name__ == "__main__":
    main()
