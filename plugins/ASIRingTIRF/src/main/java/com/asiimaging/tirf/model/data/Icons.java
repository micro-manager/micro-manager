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
import org.micromanager.ApplicationUiScale;
import org.micromanager.Studio;


public final class Icons {

   private static final URL MICROSCOPE_PATH =
         Studio.class.getResource("/org/micromanager/icons/microscope.gif");

   // Loaded by load(); these draw themselves at the current UI scale.
   public static ImageIcon CANCEL;
   public static ImageIcon CAMERA;
   public static ImageIcon CAMERA_GO;
   public static ImageIcon ARROW_RIGHT;

   public static final ImageIcon MICROSCOPE =
         new ImageIcon(Objects.requireNonNull(MICROSCOPE_PATH));

   /**
    * Loads the icons. Call before building the user interface.
    *
    * @param ui the application's UI scale, which provides scaled icons
    */
   public static void load(final ApplicationUiScale ui) {
      CANCEL = ui.icon("/org/micromanager/icons/cancel.png", Studio.class);
      CAMERA = ui.icon("/org/micromanager/icons/camera.png", Studio.class);
      CAMERA_GO = ui.icon("/org/micromanager/icons/camera_go.png", Studio.class);
      ARROW_RIGHT = ui.icon("/org/micromanager/icons/arrow_right.png", Studio.class);
   }
}
