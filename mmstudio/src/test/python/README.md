# Verification of OME-Zarr and OME-BigTIFF datasets

`verify_ome_fixtures.py` reads datasets written by Micro-Manager's OME-Zarr and OME-BigTIFF
saving with zarr-python and tifffile, which share no code with Micro-Manager, and checks
that they are what other software expects to find.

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

The script exits with status 1 when a check fails. A "KNOWN GAP" is a shortcoming of the
storage libraries that is known and does not fail the run; see the top of the script.
