# Verification of OME-Zarr and OME-BigTIFF datasets

`verify_ome_fixtures.py` reads datasets written by Micro-Manager's OME-Zarr and OME-BigTIFF
saving with zarr-python and tifffile, which share no code with Micro-Manager, and checks
that they are what other software expects to find. The OME-Zarr datasets are also validated
against OME-NGFF 0.5 with ome-zarr-models, and read with ome-zarr-py (the reader behind
napari's OME-Zarr plugin).

## Running

1. Write the fixtures: run the JUnit test `OMEVerificationFixtureTest`
   (`mmstudio/src/test/java/org/micromanager/data/internal/omestorage/`). It writes to
   `build/ome-fixtures` in its working directory, or to the directory given with
   `-Dmm.ome.fixtures=<directory>`.

2. Check them, from this directory, with [uv](https://docs.astral.sh/uv/):

   ```
   uv run verify_ome_fixtures.py [fixture-directory]
   ```

   uv creates the environment and installs the dependencies on the first run. Without an
   argument, the script looks for `build/ome-fixtures` in the current directory, the root of
   the repository, and `mmstudio`.

The script exits with status 1 when a check fails, and lists the failed checks at the end.

The datasets pass when written with version 0.3.0 or later of MM-OME-Zarr-Storage and
MM-OME-BigTiff-Storage. With version 0.2.0 the checks on the validity of the OME-Zarr
metadata, on `PhysicalSizeZ` and `TimeIncrement`, and on the OME-XML of RGB files fail.
