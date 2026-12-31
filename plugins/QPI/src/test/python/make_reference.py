"""Generate reference data for the QPI plugin unit tests from waveorder.

Run in an environment with waveorder installed:

    python make_reference.py <output directory> [--with-tf]

For each case this writes little-endian float32 files:
    <case>_stack.raw   simulated brightfield stack, (Z, Y, X)
    <case>_phase.raw   waveorder 2D phase reconstruction, (Y, X)
plus small3d_stack.raw and small3d_phase.raw, both (Z, Y, X), for the 3D model,
and with --with-tf (large, not needed by the unit test):
    <case>_tf.raw      absorption then phase transfer function,
                       (2, Z, Y, X, 2) with the last axis (re, im)

The parameters of each case are repeated in PhaseTransferFunction2DTest.java and
PhaseTransferFunction3DTest.java;
keep the two in sync.
"""

import sys
from pathlib import Path

import numpy as np
import torch
from waveorder.api import phase
from waveorder.api._utils import _position_list_from_shape_scale_offset
from waveorder.models import isotropic_thin_3d

CASES = {
    # name: (zyx_shape, transfer function settings, apply inverse settings)
    "air20x": (
        (7, 48, 64),
        dict(
            wavelength_illumination=0.532,
            yx_pixel_size=0.325,
            z_pixel_size=1.5,
            index_of_refraction_media=1.0,
            numerical_aperture_detection=0.55,
            numerical_aperture_illumination=0.4,
        ),
        dict(regularization_strength=1e-3),
    ),
    "odd_nyquist": (
        (5, 45, 63),
        dict(
            wavelength_illumination=0.532,
            yx_pixel_size=0.25,
            z_pixel_size=1.5,
            index_of_refraction_media=1.0,
            numerical_aperture_detection=0.55,
            numerical_aperture_illumination=0.4,
        ),
        dict(regularization_strength=1e-2),
    ),
    "water_offset_invert_apod": (
        (6, 40, 56),
        dict(
            wavelength_illumination=0.45,
            yx_pixel_size=0.1,
            z_pixel_size=0.3,
            index_of_refraction_media=1.33,
            numerical_aperture_detection=1.2,
            numerical_aperture_illumination=0.9,
            z_focus_offset=1.0,
            invert_phase_contrast=True,
        ),
        dict(regularization_strength=1e-3, apodization_rolloff=0.25),
    ),
    "tilt": (
        (7, 48, 48),
        dict(
            wavelength_illumination=0.532,
            yx_pixel_size=0.325,
            z_pixel_size=1.5,
            index_of_refraction_media=1.0,
            numerical_aperture_detection=0.55,
            numerical_aperture_illumination=0.4,
            tilt_angle_zenith=0.1,
            tilt_angle_azimuth=0.5,
        ),
        dict(regularization_strength=1e-3),
    ),
}


def main():
    out = Path(sys.argv[1])
    with_tf = "--with-tf" in sys.argv
    out.mkdir(parents=True, exist_ok=True)
    for name, (zyx_shape, tf_kwargs, inv_kwargs) in CASES.items():
        settings = phase.Settings(
            transfer_function=phase.TransferFunctionSettings(**tf_kwargs),
            apply_inverse=phase.ApplyInverseSettings(**inv_kwargs),
        )
        _, data = phase.simulate(
            settings,
            recon_dim=2,
            zyx_shape=zyx_shape,
            index_of_refraction_sample=tf_kwargs["index_of_refraction_media"] + 0.02,
            sphere_radius=2.0,
        )
        recon = phase.reconstruct(data, recon_dim=2, settings=settings)
        data.values[0].astype("<f4").tofile(out / f"{name}_stack.raw")
        recon.values[0, 0].astype("<f4").tofile(out / f"{name}_phase.raw")
        print(name, "phase range", float(recon.min()), float(recon.max()))

        if with_tf:
            s = settings.transfer_function.resolve_floats()
            z_positions = torch.tensor(
                _position_list_from_shape_scale_offset(zyx_shape[0], s.z_pixel_size, s.z_focus_offset),
                dtype=torch.float32,
            )
            absorption_tf, phase_tf = isotropic_thin_3d.calculate_transfer_function(
                yx_shape=zyx_shape[1:],
                yx_pixel_size=s.yx_pixel_size,
                z_position_list=z_positions,
                wavelength_illumination=s.wavelength_illumination,
                index_of_refraction_media=s.index_of_refraction_media,
                numerical_aperture_illumination=s.numerical_aperture_illumination,
                numerical_aperture_detection=s.numerical_aperture_detection,
                invert_phase_contrast=s.invert_phase_contrast,
                tilt_angle_zenith=s.tilt_angle_zenith,
                tilt_angle_azimuth=s.tilt_angle_azimuth,
            )
            tf = torch.stack((absorption_tf, phase_tf)).to(torch.complex64)
            torch.view_as_real(tf).numpy().astype("<f4").tofile(out / f"{name}_tf.raw")

    # 3D case, used by PhaseTransferFunction3DTest.
    settings = phase.Settings(
        transfer_function=phase.TransferFunctionSettings(
            wavelength_illumination=0.532,
            yx_pixel_size=0.3238,
            z_pixel_size=0.8,
            index_of_refraction_media=1.0,
            numerical_aperture_detection=0.75,
            numerical_aperture_illumination=0.4,
            invert_phase_contrast=True,
            z_padding=3,
        ),
        apply_inverse=phase.ApplyInverseSettings(regularization_strength=1e-3),
    )
    _, data = phase.simulate(
        settings, recon_dim=3, zyx_shape=(8, 40, 48), index_of_refraction_sample=1.02, sphere_radius=2.0
    )
    recon = phase.reconstruct(data, recon_dim=3, settings=settings)
    data.values[0].astype("<f4").tofile(out / "small3d_stack.raw")
    recon.values[0].astype("<f4").tofile(out / "small3d_phase.raw")
    print("small3d phase range", float(recon.min()), float(recon.max()))


if __name__ == "__main__":
    main()
