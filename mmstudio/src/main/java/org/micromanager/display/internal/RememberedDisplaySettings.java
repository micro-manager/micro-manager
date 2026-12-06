///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     mmstudio
//-----------------------------------------------------------------------------
//
// AUTHOR:       Nico Stuurman, 2019
//
// COPYRIGHT:    University of California, San Francisco, 2019
//
// LICENSE:      This file is distributed under the BSD license.
//               License text is included with the source distribution.
//
//               This file is distributed in the hope that it will be useful,
//               but WITHOUT ANY WARRANTY; without even the implied warranty
//               of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
//
//               IN NO EVENT SHALL THE COPYRIGHT OWNER OR
//               CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
//               INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES.
//

package org.micromanager.display.internal;

import java.awt.Color;
import java.util.List;
import org.micromanager.PropertyMap;
import org.micromanager.Studio;
import org.micromanager.data.SummaryMetadata;
import org.micromanager.display.ChannelDisplaySettings;
import org.micromanager.display.DisplaySettings;
import org.micromanager.propertymap.MutablePropertyMapView;

/**
 * Stores and restores Display and ChannelDisplaysetting that were last
 * used (in the case of channelDisplaySettings for a given channel)
 *
 * <p>Contains code to stay backwards compatible with RememberedChannelSettins
 * mechanism to store settings.  Remove this code after 9/2020
 *
 * @author nico
 */
public class RememberedDisplaySettings {
   // Appended to the profile key of settings stored for RGB images
   private static final String RGB_KEY_SUFFIX = "#RGB";
   // Number of components of an RGB image
   private static final int RGB_COMPONENT_COUNT = 3;

   /**
    * Stores given ChannelDisplaySettings for given channel in the user profile.
    *
    * @param studio       Object used to get access to profile
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param cds          Settings to be stored
    */
   public static void storeChannel(Studio studio,
                                   String channelGroup,
                                   String channelName,
                                   ChannelDisplaySettings cds) {
      storeChannel(studio, channelGroup, channelName, cds, false);
   }

   /**
    * Stores given ChannelDisplaySettings for given channel in the user profile.
    *
    * <p>Settings of RGB images are kept apart from those of grayscale images of
    * the same channel: their component scaling refers to a different number of
    * components and a different intensity range (8 bits per component), so
    * sharing them would apply e.g. 16-bit grayscale limits to the red component.
    *
    * @param studio       Object used to get access to profile
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param cds          Settings to be stored
    * @param rgb          Whether the settings belong to an RGB image
    */
   public static void storeChannel(Studio studio,
                                   String channelGroup,
                                   String channelName,
                                   ChannelDisplaySettings cds,
                                   boolean rgb) {
      if (cds == null || channelName == null) {
         return;
      }
      channelGroup = nonNullGroup(channelGroup);
      String key = generateChannelKey(channelGroup, channelName, rgb);
      MutablePropertyMapView settings =
            studio.profile().getSettings(RememberedDisplaySettings.class);
      if (cds instanceof DefaultChannelDisplaySettings) {
         DefaultChannelDisplaySettings dcds = (DefaultChannelDisplaySettings) cds;
         // for safety, ensure channelgroup and channelname are stored with ChannelDisplaySettings
         if (!dcds.getName().equals(channelName)) {
            dcds = (DefaultChannelDisplaySettings)
                  dcds.copyBuilder().groupName(channelGroup).name(channelName).build();
         }
         PropertyMap pMap = dcds.toPropertyMap();
         settings.putPropertyMap(key, pMap);
      } else {
         studio.logs().logError(
               "Encountered ChannelDisplaySettings that could not be cast to "
                     + "DefaultChannelDisplaySettings");
      }
   }

   /**
    * Stores ChannelDisplaySettings for a channel of a grayscale image as seen with
    * a specific camera. See
    * {@link #storeChannel(Studio, String, String, String, ChannelDisplaySettings, boolean)}.
    *
    * @param studio       Object used to get access to profile
    * @param cameraKey    Identifies the camera (signature); null or empty means shared
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param cds          Settings to be stored
    */
   public static void storeChannel(Studio studio,
                                   String cameraKey,
                                   String channelGroup,
                                   String channelName,
                                   ChannelDisplaySettings cds) {
      storeChannel(studio, cameraKey, channelGroup, channelName, cds, false);
   }

   /**
    * Stores ChannelDisplaySettings for a channel as seen with a specific camera
    * (e.g. "Camera|16|1": camera label, bit depth, number of components).
    * The full settings (ranges, gamma, etc.) are stored under a key specific to the
    * camera, so that cameras with different bit depths or RGB vs. grayscale do
    * not overwrite each other's ranges.
    *
    * <p>The shared (camera independent) channel color is not written here. That is
    * done by DisplayUIController.applyDisplaySettings(), which also posts the
    * ChannelColorEvent that keeps e.g. the acquisition channel table in step; it
    * detects a color change by comparing with the stored color, so writing the
    * color here first would suppress that event.
    *
    * @param studio       Object used to get access to profile
    * @param cameraKey    Identifies the camera (signature); null or empty means shared
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param cds          Settings to be stored
    * @param rgb          Whether the settings belong to an RGB image. Only used
    *                     without a camera key; the camera key already tells RGB
    *                     and grayscale apart.
    */
   public static void storeChannel(Studio studio,
                                   String cameraKey,
                                   String channelGroup,
                                   String channelName,
                                   ChannelDisplaySettings cds,
                                   boolean rgb) {
      if (cds == null || channelName == null) {
         return;
      }
      if (cameraKey == null || cameraKey.isEmpty()) {
         // Keep the stored color, for the same reason as above.
         Color storedColor = loadChannel(studio, channelGroup, channelName,
               cds.getColor(), rgb).getColor();
         storeChannel(studio, channelGroup, channelName,
               cds.copyBuilder().color(storedColor).build(), rgb);
         return;
      }
      channelGroup = nonNullGroup(channelGroup);
      if (!(cds instanceof DefaultChannelDisplaySettings)) {
         studio.logs().logError(
               "Encountered ChannelDisplaySettings that could not be cast to "
                     + "DefaultChannelDisplaySettings");
         return;
      }
      DefaultChannelDisplaySettings dcds = (DefaultChannelDisplaySettings)
            cds.copyBuilder().groupName(channelGroup).name(channelName).build();
      studio.profile().getSettings(RememberedDisplaySettings.class).putPropertyMap(
            generateChannelKey(cameraKey, channelGroup, channelName),
            dcds.toPropertyMap());
   }

   /**
    * Loads ChannelDisplaySettings from profile.  For backwards compatibility,
    * will load from RememberChannelSettings if this class' stored settings
    * are not found.  Returns defaults if nothing is found.
    *
    * @param studio       Object used to get access to profile
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param defaultColor If nothing was found, use this color as the default color
    *                     will be ignored when null
    * @return Stored or Default ChannelDisplaySetting
    */
   public static ChannelDisplaySettings loadChannel(Studio studio,
                                                    String channelGroup, String channelName,
                                                    Color defaultColor) {
      return loadChannel(studio, channelGroup, channelName, defaultColor, false);
   }

   /**
    * Loads ChannelDisplaySettings from profile, for a grayscale or an RGB image.
    *
    * <p>For RGB images, settings stored for RGB images of this channel are used.
    * If there are none, the channel's grayscale settings are used for everything
    * except the component scaling, which is reset to defaults (the grayscale
    * limits are meaningless for the components of an RGB image).
    *
    * @param studio       Object used to get access to profile
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param defaultColor If nothing was found, use this color as the default color
    *                     will be ignored when null
    * @param rgb          Whether the settings will be used for an RGB image
    * @return Stored or Default ChannelDisplaySetting
    */
   public static ChannelDisplaySettings loadChannel(Studio studio,
                                                    String channelGroup, String channelName,
                                                    Color defaultColor, boolean rgb) {
      if (rgb) {
         String rgbGroup = nonNullGroup(channelGroup);
         String rgbKey = generateChannelKey(rgbGroup, channelName, true);
         MutablePropertyMapView settings =
               studio.profile().getSettings(RememberedDisplaySettings.class);
         if (settings.containsPropertyMap(rgbKey)) {
            return DefaultChannelDisplaySettings.fromPropertyMap(
                  settings.getPropertyMap(rgbKey, null), rgbGroup, channelName);
         }
         ChannelDisplaySettings gray = loadChannel(studio, channelGroup, channelName,
               defaultColor, false);
         ChannelDisplaySettings.Builder builder = gray.copyBuilder();
         // Grayscale settings may hold only one or two components. Set all three
         // RGB components explicitly: the display only applies the components that
         // are present, so a missing one would keep the previous channel's scaling.
         int nComponents = Math.max(RGB_COMPONENT_COUNT, gray.getNumberOfComponents());
         for (int c = 0; c < nComponents; ++c) {
            builder.component(c, DefaultComponentDisplaySettings.builder().build());
         }
         return builder.build();
      }
      channelGroup = nonNullGroup(channelGroup);
      String key = generateChannelKey(channelGroup, channelName);
      MutablePropertyMapView settings =
            studio.profile().getSettings(RememberedDisplaySettings.class);
      if (settings.containsPropertyMap(key)) {
         return DefaultChannelDisplaySettings.fromPropertyMap(
               settings.getPropertyMap(key, null), channelGroup, channelName);
      }
      ChannelDisplaySettings.Builder cdsBuilder =
            DefaultChannelDisplaySettings.builder().groupName(channelGroup)
                  .name(channelName).component(1);
      if (defaultColor != null) {
         cdsBuilder.color(defaultColor);
      }
      ChannelDisplaySettings cds = cdsBuilder.build();
      storeChannel(studio, channelGroup, channelName, cds);
      return cds;
   }

   /**
    * Loads ChannelDisplaySettings for a channel as seen with a specific camera.
    * Falls back to the shared (camera independent) settings when nothing was stored
    * for this camera.  The color is always taken from the shared entry, so that
    * channel colors are consistent across cameras.
    *
    * @param studio       Object used to get access to profile
    * @param cameraKey    Identifies the camera (signature); null or empty means shared
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param defaultColor If nothing was found, use this color as the default color
    *                     will be ignored when null
    * @return Stored or Default ChannelDisplaySetting
    */
   public static ChannelDisplaySettings loadChannel(Studio studio,
                                                    String cameraKey,
                                                    String channelGroup,
                                                    String channelName,
                                                    Color defaultColor) {
      return loadChannel(studio, cameraKey, channelGroup, channelName, defaultColor, false);
   }

   /**
    * Loads ChannelDisplaySettings for a channel as seen with a specific camera, for
    * a grayscale or an RGB image. Falls back to the shared (camera independent)
    * settings for this kind of image (see
    * {@link #loadChannel(Studio, String, String, Color, boolean)}) when nothing was
    * stored for this camera. The color is always taken from the shared entry, so
    * that channel colors are consistent across cameras.
    *
    * @param studio       Object used to get access to profile
    * @param cameraKey    Identifies the camera (signature); null or empty means shared
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param defaultColor If nothing was found, use this color as the default color
    *                     will be ignored when null
    * @param rgb          Whether the settings will be used for an RGB image
    * @return Stored or Default ChannelDisplaySetting
    */
   public static ChannelDisplaySettings loadChannel(Studio studio,
                                                    String cameraKey,
                                                    String channelGroup,
                                                    String channelName,
                                                    Color defaultColor,
                                                    boolean rgb) {
      ChannelDisplaySettings shared = loadChannel(studio, channelGroup, channelName,
            defaultColor, rgb);
      if (cameraKey == null || cameraKey.isEmpty()) {
         return shared;
      }
      // The channel color lives in the grayscale shared entry (storeChannelColor()).
      Color sharedColor = rgb
            ? loadChannel(studio, channelGroup, channelName, defaultColor).getColor()
            : shared.getColor();
      channelGroup = nonNullGroup(channelGroup);
      String key = generateChannelKey(cameraKey, channelGroup, channelName);
      MutablePropertyMapView settings =
            studio.profile().getSettings(RememberedDisplaySettings.class);
      if (!settings.containsPropertyMap(key)) {
         return shared.copyBuilder().color(sharedColor).build();
      }
      return DefaultChannelDisplaySettings.fromPropertyMap(
                  settings.getPropertyMap(key, null), channelGroup, channelName)
            .copyBuilder().color(sharedColor).build();
   }

   /**
    * Updates only the color of the shared (camera independent) remembered settings
    * for the given channel.  Does nothing when the color is unchanged.
    *
    * @param studio       Object used to get access to profile
    * @param channelGroup Group to which the channel belongs
    * @param channelName  Channel name
    * @param color        New color for this channel
    */
   public static void storeChannelColor(Studio studio, String channelGroup,
                                        String channelName, Color color) {
      if (channelName == null || color == null) {
         return;
      }
      ChannelDisplaySettings shared = loadChannel(studio, channelGroup, channelName, color);
      if (!color.equals(shared.getColor())) {
         storeChannel(studio, channelGroup, channelName,
               shared.copyBuilder().color(color).build());
      }
   }

   /**
    * Given the channels in summary metadata, constructs a DisplaySettings
    * object with the ChannelDisplaySettings appropriate for each channel
    * Note: the "overall" DisplaySettings (i.e. everything unrelated
    * to channels) are not stored (yet).
    *
    * @param studio  The Studio object
    * @param summary Summary metadata for the dataset used
    * @return DisplaySettings apprpiate for each channel in the summary metadaya
    */
   public static DisplaySettings loadDefaultDisplaySettings(Studio studio,
                                                            SummaryMetadata summary) {
      return loadDefaultDisplaySettings(studio, summary, 0);
   }

   /**
    * As {@link #loadDefaultDisplaySettings(Studio, SummaryMetadata)}, but also covers
    * channels that have data but no entry in the summary's channel names.
    *
    * @param studio    The Studio object
    * @param summary   Summary metadata for the dataset used
    * @param nChannels Number of channels in the data (e.g. getNextIndex(Coords.CHANNEL))
    * @return DisplaySettings appropriate for each channel
    */
   public static DisplaySettings loadDefaultDisplaySettings(Studio studio,
                                                            SummaryMetadata summary,
                                                            int nChannels) {
      return loadDefaultDisplaySettings(studio, summary, nChannels, false);
   }

   /**
    * As {@link #loadDefaultDisplaySettings(Studio, SummaryMetadata, int)}, for
    * grayscale or RGB data.
    *
    * @param studio    The Studio object
    * @param summary   Summary metadata for the dataset used
    * @param nChannels Number of channels in the data (e.g. getNextIndex(Coords.CHANNEL))
    * @param rgb       Whether the data are RGB images
    * @return DisplaySettings appropriate for each channel
    */
   public static DisplaySettings loadDefaultDisplaySettings(Studio studio,
                                                            SummaryMetadata summary,
                                                            int nChannels,
                                                            boolean rgb) {
      DisplaySettings.Builder builder = DefaultDisplaySettings.builder();
      String channelGroup = nonNullGroup(summary.getChannelGroup());
      int numChannels = Math.max(summary.getChannelNameList().size(), nChannels);
      for (int ch = 0; ch < numChannels; ch++) {
         String channelName = summary.getSafeChannelName(ch);
         ChannelDisplaySettings cds = loadChannel(studio, channelGroup, channelName, null,
               rgb);
         builder.channel(ch, cds);
      }
      if (numChannels > 1) {
         builder.colorModeComposite();
      }
      builder.autostretch(true);
      return builder.build();
   }

   /**
    * Some MM versions have stored DisplaySettings without storing ChannelNames
    * This causes the channel names not to be shown in the Intensity Inspector
    * Panels.  Fix this here.
    *
    * @param displaySettings Settings as read from disk
    * @param summary         Metadata of the datastore, will be used to fill in missing info
    * @return Copy of the input with Channelgroup and Channelnames from the summary
    *     metadata if they were empty in the input.
    */
   public static DisplaySettings fixMissingInfo(
         DisplaySettings displaySettings, SummaryMetadata summary) {
      DisplaySettings.Builder builder = displaySettings.copyBuilder();
      String channelGroup = nonNullGroup(summary.getChannelGroup());
      List<String> channelNames = summary.getChannelNameList();
      for (int ch = 0; ch < channelNames.size(); ch++) {
         String channelName = summary.getSafeChannelName(ch);
         ChannelDisplaySettings cdSettings =
               displaySettings.getChannelSettings(ch);  // check for null?
         ChannelDisplaySettings.Builder cddBuilder = cdSettings.copyBuilder();
         if (cdSettings.getGroupName().isEmpty()) {
            cddBuilder.groupName(channelGroup);
         }
         if (cdSettings.getName().isEmpty()) {
            cddBuilder.name(channelName);
         }
         builder.channel(ch, cddBuilder.build());
      }
      return builder.build();
   }


   // SummaryMetadata.getChannelGroup() is null for datasets without a group (e.g. built by
   // scripts); "" is the "no group" value ChannelDisplaySettings uses.
   private static String nonNullGroup(String channelGroup) {
      return channelGroup == null ? "" : channelGroup;
   }

   private static String generateChannelKey(String channelGroup, String channelName) {
      return channelGroup + ":" + channelName;
   }

   private static String generateChannelKey(String channelGroup, String channelName,
                                            boolean rgb) {
      String key = generateChannelKey(channelGroup, channelName);
      return rgb ? key + RGB_KEY_SUFFIX : key;
   }

   private static String generateChannelKey(String key, String channelGroup, String channelName) {
      if (key == null || key.isEmpty()) {
         return generateChannelKey(channelGroup, channelName);
      }
      return key + ":" + channelGroup + ":" + channelName;
   }


}
