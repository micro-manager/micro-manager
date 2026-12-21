/*
 * Project: ASI Ring TIRF Control
 * License: BSD 3-clause, see LICENSE.md
 * Author: Brandon Simpson (brandon@asiimaging.com)
 * Copyright (c) 2022, Applied Scientific Instrumentation
 */

package com.asiimaging.tirf.model.data;

import java.net.URL;
import java.util.Objects;
import javax.swing.ImageIcon;
import org.micromanager.Studio;
import org.micromanager.internal.utils.ScaledIcon;


public final class Icons {

   private static final URL MICROSCOPE_PATH =
         Studio.class.getResource("/org/micromanager/icons/microscope.gif");

   public static final ImageIcon CANCEL = ScaledIcon.get("/org/micromanager/icons/cancel.png");
   public static final ImageIcon CAMERA = ScaledIcon.get("/org/micromanager/icons/camera.png");
   public static final ImageIcon CAMERA_GO =
         ScaledIcon.get("/org/micromanager/icons/camera_go.png");
   public static final ImageIcon ARROW_RIGHT =
         ScaledIcon.get("/org/micromanager/icons/arrow_right.png");
   public static final ImageIcon MICROSCOPE =
         new ImageIcon(Objects.requireNonNull(MICROSCOPE_PATH));
}