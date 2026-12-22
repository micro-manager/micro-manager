///////////////////////////////////////////////////////////////////////////////
//PROJECT:       Micro-Manager
//SUBSYSTEM:     Events API
//-----------------------------------------------------------------------------
//
// COPYRIGHT:    University of California, San Francisco, 2026
//
// LICENSE:      This file is distributed under the BSD license.
//               License text is included with the source distribution.

package org.micromanager.events;

import org.micromanager.MMEvent;

/**
 * Signals that the size of the user interface changed (see
 * {@link org.micromanager.ApplicationUiScale}).
 *
 * <p>This event is posted on the Event Dispatch Thread, after the windows
 * that were open have been adjusted. Most code does not need it. It is for
 * code that keeps fonts or pixel sizes around, draws by itself, or holds
 * components that were not in any window when the scale changed (those
 * were not adjusted).
 *
 * <p>The default implementation of this event is posted on the Studio event
 * bus, so subscribe using {@link org.micromanager.events.EventManager}.
 */
public interface UiScaleChangedEvent extends MMEvent {

   /**
    * Returns the scale factor now in effect, as chosen by the user.
    *
    * @return the new scale factor; 1.0 is the default size
    */
   float getFactor();

   /**
    * Returns the number of screen pixels per unscaled pixel now in effect.
    *
    * @return the new value of {@code ApplicationUiScale.getPixelFactor()}
    */
   float getPixelFactor();

   /**
    * Returns the number of screen pixels per unscaled pixel before the
    * change. Multiply a length by {@code getPixelFactor() /
    * getPreviousPixelFactor()} to bring it from the old to the new scale.
    *
    * @return the previous value of {@code ApplicationUiScale.getPixelFactor()}
    */
   float getPreviousPixelFactor();
}
