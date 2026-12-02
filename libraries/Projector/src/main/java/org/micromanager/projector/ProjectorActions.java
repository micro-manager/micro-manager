package org.micromanager.projector;

import ij.gui.EllipseRoi;
import ij.gui.Line;
import ij.gui.OvalRoi;
import ij.gui.PointRoi;
import ij.gui.PolygonRoi;
import ij.gui.Roi;
import ij.process.FloatPolygon;
import java.awt.Polygon;
import java.awt.Rectangle;
import java.awt.geom.Point2D;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import mmcorej.CMMCore;
import org.micromanager.Studio;
import org.micromanager.internal.utils.ReportingUtils;
import org.micromanager.projector.internal.MappingStorage;
import org.micromanager.projector.internal.ProjectorControlForm;
import org.micromanager.projector.internal.Utils;
import org.micromanager.projector.internal.devices.Galvo;
import org.micromanager.projector.internal.devices.SLM;
import org.micromanager.propertymap.MutablePropertyMapView;

/**
 * API for Projector (SLM or galvo pair) actions.
 *
 * @author Nico
 */
public abstract class ProjectorActions {

   /**
    * Creates a ProjectionDevice from the first SLM (or Galvo if no SLM is present) found by the
    * Micro-Manager Core.
    *
    * @param studio The main micro-manager object
    * @return First ProjectionDevice found
    */
   public static ProjectionDevice getProjectionDevice(Studio studio) {
      ProjectionDevice dev = null;
      CMMCore core = studio.core();
      String slm = core.getSLMDevice();
      String galvo = core.getGalvoDevice();

      if (slm.length() > 0) {
         dev = new SLM(studio, core, 20);
      } else if (galvo.length() > 0) {
         dev = new Galvo(studio, core);
      }
      return dev;
   }

   /**
    * Loads the mapping between camera and projector from user profile.
    *
    * @param app Studio object to provide profile.
    * @param dev projection device for which we request the mapping.
    * @return Mapping between camera and projector.
    */
   public static Mapping loadMapping(Studio app,
         ProjectionDevice dev) {
      MutablePropertyMapView settings = app.profile().getSettings(
            ProjectorControlForm.class);
      return MappingStorage.loadMapping(app.core(), dev, settings.toPropertyMap());
   }

   /**
    * Sets the exposure time for the photo-targeting device.
    *
    * @param dev        ProjectionDevice to be used
    * @param intervalUs new exposure time in micros
    */
   public static void setExposure(ProjectionDevice dev, double intervalUs) {
      long previousExposure = dev.getExposure();
      long newExposure = (long) intervalUs;
      if (previousExposure != newExposure) {
         dev.setExposure(newExposure);
      }
   }

   /**
    * Sets the ROI interval time for the photo-targeting device in microseconds.
    *
    * @param dev        ProjectionDevice to be used
    * @param intervalUs new interval time in microseconds
    */
   public static void setRoiIntervalUs(ProjectionDevice dev, double intervalUs) {
      long previousInterval = dev.getRoiInterval();
      long newInterval = (long) intervalUs;
      if (previousInterval != newInterval) {
         dev.setRoiInterval(newInterval);
      }
   }


   /**
    * Displays a spot at position x,y.
    *
    * @param dev ProjectionDevice to be used
    * @param x   coordinate of ProjectionDevice
    * @param y   coordinate of ProjectionDevice
    */
   public static void displaySpot(ProjectionDevice dev, double x, double y) {
      if (x >= dev.getXMinimum() && x < (dev.getXRange() + dev.getXMinimum())
            && y >= dev.getYMinimum() && y < (dev.getYRange() + dev.getYMinimum())) {
         dev.displaySpot(x, y);
      }
   }

   /**
    * Activates a spot at the center of the Galvo/SLM range.
    *
    * @param dev ProjectionDevice to be used
    */
   public static void displayCenterSpot(ProjectionDevice dev) {
      double x = dev.getXRange() / 2 + dev.getXMinimum();
      double y = dev.getYRange() / 2 + dev.getYMinimum();
      dev.displaySpot(x, y);
   }

   /**
    * Returns ROIs, transformed by the current mapping.
    *
    * @param rois          Array of ImageJ Rois to be converted
    * @param mapping       contains information about the camera/device mapping
    * @param cameraROI     current ROI of the camera.  Will be ignored when null
    * @param cameraBinning current binning of the camera.  Assumed to be 1 when null
    * @return list of Rois converted into Polygons
    */
   public static List<FloatPolygon> transformROIs(Roi[] rois,
         Mapping mapping, Rectangle cameraROI, Integer cameraBinning) {
      return ProjectorActions.transformRoiPolygons(roisAsPolygons(rois), mapping,
            cameraROI, cameraBinning);
   }

   /**
    * Transform the Roi polygons with the given nonlinear mapping.
    *
    * @param roiPolygons Polygons to be transformed
    * @param mapping     Contains information about the camera/device mapping
    * @param cameraROI     current ROI of the camera.  Will be ignored when null
    * @param cameraBinning current binning of the camera.  Assumed to be 1 when null
    * @return List of polygons in projection device coordinates
    */
   public static List<FloatPolygon> transformRoiPolygons(
         Polygon[] roiPolygons, Mapping mapping, Rectangle cameraROI, Integer cameraBinning) {
      ArrayList<FloatPolygon> transformedROIs = new ArrayList<>();
      for (Polygon roiPolygon : roiPolygons) {
         FloatPolygon targeterPolygon = new FloatPolygon();
         try {
            Point2D targeterPoint;
            for (int i = 0; i < roiPolygon.npoints; ++i) {
               Point2D.Double imagePoint = new Point2D.Double(
                     roiPolygon.xpoints[i], roiPolygon.ypoints[i]);
               // targeterPoint = transformAndMirrorPoint(mapping, imagePoint);
               targeterPoint = transformPoint(mapping, imagePoint, cameraROI, cameraBinning);
               if (targeterPoint == null) {
                  throw new Exception();
               }
               targeterPolygon.addPoint((float) targeterPoint.getX(),
                     (float) targeterPoint.getY());
            }
            transformedROIs.add(targeterPolygon);
         } catch (Exception ex) {
            ReportingUtils.showError(ex);
            break;
         }
      }
      return transformedROIs;
   }


   /**
    * Converts an array of ImageJ Rois to an array of Polygons. Handles EllipseRois and compound
    * Point ROIs.
    *
    * @param rois ImageJ Rois to be converted to Polygons
    * @return Polygons representing the input ImageJ Rois
    */
   public static Polygon[] roisAsPolygons(Roi[] rois) {
      Roi[] cleanROIs = homogenizeROIs(rois);
      List<Polygon> roiPolygons = new ArrayList<>();
      for (Roi roi : cleanROIs) {
         roiPolygons.add(asPolygon(roi));
      }
      return roiPolygons.toArray(new Polygon[0]);
   }


   /**
    * Transform a point in camera coordinates to projector coordinates, given the mapping, which
    * contains a Map of polygon cells to AffineTransforms.
    *
    * @param mapping       Map of cells (quadrants) on the camera image, that each contain the
    *                      affineTransform appropriate to that cell
    * @param pt            Point to be transformed from camera to projector coordinates
    * @param cameraROI     - current ROI of the camera
    * @param cameraBinning - current binning of the camera
    * @return Point in projector coordinates
    */
   public static Point2D.Double transformPoint(Mapping mapping,
         Point2D.Double pt, Rectangle cameraROI, Integer cameraBinning) {
      if (cameraROI != null) {
         if (cameraBinning == null) {
            cameraBinning = 1;
         }
         double factor = (double) cameraBinning / (double) mapping.getBinning();
         pt.x = (pt.x + cameraROI.x - mapping.getCameraROI().getX()) * factor;
         pt.y = (pt.y + cameraROI.y - mapping.getCameraROI().getY()) * factor;
      }
      final Point2D.Double offset = mapping.getOffset();
      pt.x -= offset.x;
      pt.y -= offset.y;
      Set<Polygon> set = mapping.getMap().keySet();
      // First find out if the given point is inside a cell, and if so,
      // transform it with that cell's AffineTransform.
      for (Polygon poly : set) {
         if (poly.contains(pt)) {
            return (Point2D.Double) mapping.getMap().get(poly).transform(pt, null);
         }
      }
      // The point isn't inside any cell, so search for the closest cell
      // and use the AffineTransform from that.
      double minDistance = Double.MAX_VALUE;
      Polygon bestPoly = null;
      for (Polygon poly : set) {
         double distance = Utils.meanPosition2D(Utils.getVertices(poly)).distance(pt.x, pt.y);
         if (minDistance > distance) {
            bestPoly = poly;
            minDistance = distance;
         }
      }
      if (bestPoly == null) {
         throw new RuntimeException("Unable to map point to device.");
      }
      return (Point2D.Double) mapping.getMap().get(bestPoly).transform(pt, null);
   }

   /**
    * Transforms an image from camera coordinates to projection device coordinates and
    * displays on the projection device.
    *
    * @param mapping Defines the mapping between camera and projection device.
    * @param dev Projection device
    * @param inputImage image (in camera coordinates) to be displayed on the projection device
    * @param width image width
    * @param height image height
    * @param cameraROI Current ROI of the camera
    * @param cameraBinning Current binning of the camera
    */
   public static void transformAndSetMask(Mapping mapping,
         ProjectionDevice dev, byte[] inputImage, int width, int height,
         Rectangle cameraROI, Integer cameraBinning) {
      if (!(dev instanceof SLM)) {
         ReportingUtils.logError("ProjectorActions: ProjectionsDevice is not an SLM");
         return;
      }
      if (inputImage.length != width * height) {
         // how do we let the caller know?
         return;
      }
      SLM slm = (SLM) dev;
      int slmWidth = (int) slm.getXRange();
      int slmHeight = (int) slm.getYRange();
      byte[] outputImage = new byte[slmWidth * slmHeight];
      for (int x = 0; x < width; x++) {
         for (int y = 0; y < height; y++) {
            if (inputImage[x + y * width] != 0) {
               Point2D.Double rp = transformPoint(mapping,
                     new Point2D.Double(x, y), cameraROI, cameraBinning);
               int xt = (int) rp.x;
               int yt = (int) rp.y;
               if (0 <= xt && xt < slmWidth && 0 <= yt && yt < slmHeight) {
                  outputImage[xt + yt * slmWidth] = -1;
               }
            }
         }
      }
      slm.displaySLMImage(outputImage);
   }

   // ************* Private methods ************** //

   // Converts an ROI to a Polygon.
   private static Polygon asPolygon(Roi roi) {
      if ((roi.getType() == Roi.POINT)
            || (roi.getType() == Roi.FREEROI)
            || (roi.getType() == Roi.POLYGON)
            || (roi.getType() == Roi.RECTANGLE)) {
         return roi.getPolygon();
      } else {
         throw new RuntimeException("Can't use this type of ROI.");
      }
   }

   // We can't handle Ellipse Rois and compound PointRois directly.
   private static Roi[] homogenizeROIs(Roi[] rois) {
      List<Roi> roiList = new ArrayList<>();
      for (Roi roi : rois) {
         switch (roi.getType()) {
            case Roi.POINT:
               Polygon poly = roi.getPolygon();
               for (int i = 0; i < poly.npoints; ++i) {
                  roiList.add(new PointRoi(
                        poly.xpoints[i],
                        poly.ypoints[i]));
               }
               break;
            case Roi.LINE:
               roiList.add(lineRoiToPolygon(roi));
               break;
            case Roi.OVAL:
               roiList.add(asEllipseRoi((OvalRoi) roi));
               break;
            default:
               roiList.add(roi);
               break;
         }
      }
      return roiList.toArray(new Roi[roiList.size()]);
   }

   // Converts a Line ROI to a PolygonRoi.
   // Uses Roi.getStrokeWidth() as the line thickness (defaults to 1 if unset).
   // Stroke width <= 1: returns a 2-point degenerate polygon (thin trace).
   // Stroke width > 1: returns the 4-corner rectangle of the thick line.
   private static Roi lineRoiToPolygon(Roi roi) {
      Line lineRoi = (Line) roi;
      double x1 = lineRoi.x1d;
      double y1 = lineRoi.y1d;
      double x2 = lineRoi.x2d;
      double y2 = lineRoi.y2d;
      double strokeWidth = roi.getStrokeWidth();
      if (strokeWidth < 1.0) {
         strokeWidth = 1.0;
      }

      if (strokeWidth <= 1.0) {
         float[] xs = {(float) x1, (float) x2};
         float[] ys = {(float) y1, (float) y2};
         return new PolygonRoi(xs, ys, 2, Roi.POLYGON);
      }

      double dx = x2 - x1;
      double dy = y2 - y1;
      double len = Math.sqrt(dx * dx + dy * dy);
      if (len == 0.0) {
         // Zero-length line: single point.
         float[] xs = {(float) x1};
         float[] ys = {(float) y1};
         return new PolygonRoi(xs, ys, 1, Roi.POLYGON);
      }

      // Unit perpendicular vector (90 degrees CCW from line direction).
      double perpX = -dy / len;
      double perpY =  dx / len;
      double halfWidth = strokeWidth / 2.0;

      // 4 corners: start-left, start-right, end-right, end-left
      float[] xs = {
         (float) (x1 + perpX * halfWidth),
         (float) (x1 - perpX * halfWidth),
         (float) (x2 - perpX * halfWidth),
         (float) (x2 + perpX * halfWidth)
      };
      float[] ys = {
         (float) (y1 + perpY * halfWidth),
         (float) (y1 - perpY * halfWidth),
         (float) (y2 - perpY * halfWidth),
         (float) (y2 + perpY * halfWidth)
      };
      return new PolygonRoi(xs, ys, 4, Roi.POLYGON);
   }

   // Convert an OvalRoi to an EllipseRoi.
   private static Roi asEllipseRoi(OvalRoi roi) {
      Rectangle bounds = roi.getBounds();
      double aspectRatio = bounds.width / (double) bounds.height;
      if (aspectRatio < 1) {
         return new EllipseRoi(bounds.x + bounds.width / 2,
               bounds.y,
               bounds.x + bounds.width / 2,
               bounds.y + bounds.height,
               aspectRatio);
      } else {
         return new EllipseRoi(bounds.x,
               bounds.y + bounds.height / 2,
               bounds.x + bounds.width,
               bounds.y + bounds.height / 2,
               1 / aspectRatio);
      }
   }

}