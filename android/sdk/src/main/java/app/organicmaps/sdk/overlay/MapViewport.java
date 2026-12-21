package app.organicmaps.sdk.overlay;

import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Mercator to screen-pixel projection of the current map view, for drawing Android views on top of the map.
 * Coordinates use the core's mercator space: x is longitude, y is {@link #latToY(double)}.
 */
public final class MapViewport
{
  public interface Listener
  {
    /** Called on the main thread with values in the {@link #fromNative(double[])} layout. */
    void onViewportChanged(@NonNull double[] values);
  }

  public final double m00;
  public final double m01;
  public final double m10;
  public final double m11;
  public final double m20;
  public final double m21;
  public final boolean isPerspective;

  private MapViewport(@NonNull double[] v)
  {
    m00 = v[0];
    m01 = v[1];
    m10 = v[2];
    m11 = v[3];
    m20 = v[4];
    m21 = v[5];
    isPerspective = v[6] != 0;
  }

  @NonNull
  public static MapViewport fromNative(@NonNull double[] values)
  {
    return new MapViewport(values);
  }

  /** Current view, or null if the core has not reported a usable one yet. */
  @MainThread
  @Nullable
  public static MapViewport current()
  {
    final MapViewport v = new MapViewport(nativeGetViewport());
    return v.pixelsPerUnit() > 0 ? v : null;
  }

  public double toPixelX(double x, double y)
  {
    return x * m00 + y * m10 + m20;
  }

  public double toPixelY(double x, double y)
  {
    return x * m01 + y * m11 + m21;
  }

  /** Screen pixels per mercator unit (one unit is one degree of longitude). */
  public double pixelsPerUnit()
  {
    return Math.hypot(m00, m01);
  }

  /** Clockwise screen angle of north, in degrees; add a compass bearing to get its on-screen direction. */
  public double northDegrees()
  {
    // North (0, 1) in mercator maps to (m10, m11) on screen, where y grows downwards.
    return Math.toDegrees(Math.atan2(m10, -m11));
  }

  public double toMercatorX(double px, double py)
  {
    final double det = m00 * m11 - m01 * m10;
    return ((px - m20) * m11 - (py - m21) * m10) / det;
  }

  public double toMercatorY(double px, double py)
  {
    final double det = m00 * m11 - m01 * m10;
    return ((py - m21) * m00 - (px - m20) * m01) / det;
  }

  public static double latToY(double lat)
  {
    final double clamped = Math.max(-86.0, Math.min(86.0, lat));
    final double sin = Math.sin(Math.toRadians(clamped));
    return Math.toDegrees(0.5 * Math.log((1.0 + sin) / (1.0 - sin)));
  }

  public static double yToLat(double y)
  {
    return Math.toDegrees(Math.atan(Math.sinh(Math.toRadians(y))));
  }

  @MainThread
  public static native void nativeSetListener(@Nullable Listener listener);

  @MainThread
  private static native double[] nativeGetViewport();
}
