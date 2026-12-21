package app.organicmaps.live;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.location.Location;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import app.organicmaps.MwmApplication;
import app.organicmaps.sdk.location.LocationState;
import app.organicmaps.sdk.location.SensorHelper;
import app.organicmaps.sdk.location.SensorListener;
import app.organicmaps.sdk.overlay.MapViewport;
import app.organicmaps.sdk.routing.RoutingController;

/**
 * Google Maps-style heading beam: a soft blue cone from the edge of the position dot, pointing where the phone
 * faces. The dot itself is drawn by the map engine; this only adds the beam while a compass reading is fresh.
 */
final class HeadingCone implements SensorListener
{
  private static final long STALE_MS = 3000;
  private static final float HALF_ANGLE = 32f;
  private static final int BLUE = 0x4285F4;

  @NonNull
  private final LiveOverlayView mHost;
  private final float mDotRadius;
  private final float mLength;
  private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path mPath = new Path();
  private double mNorth;
  private long mLastCompass;
  private double mDrawnNorth = Double.NaN;
  private boolean mListening;

  HeadingCone(@NonNull LiveOverlayView host)
  {
    mHost = host;
    final float density = host.getResources().getDisplayMetrics().density;
    mDotRadius = 9f * density;
    mLength = 56f * density;
    final int solid = Color.argb(115, Color.red(BLUE), Color.green(BLUE), Color.blue(BLUE));
    final int clear = Color.argb(0, Color.red(BLUE), Color.green(BLUE), Color.blue(BLUE));
    final float start = mDotRadius / mLength;
    mPaint.setShader(new RadialGradient(0, 0, mLength, new int[] {clear, clear, solid, clear},
                                        new float[] {0f, start, start + 0.01f, 1f}, Shader.TileMode.CLAMP));
    mPaint.setStyle(Paint.Style.FILL);
  }

  void setListening(boolean listening)
  {
    if (listening == mListening)
      return;
    mListening = listening;
    final SensorHelper sensors = MwmApplication.from(mHost.getContext()).getSensorHelper();
    if (listening)
      sensors.addListener(this);
    else
      sensors.removeListener(this);
  }

  @Override
  public void onCompassUpdated(double north)
  {
    mNorth = north;
    final boolean wasFresh = isFresh();
    mLastCompass = SystemClock.elapsedRealtime();
    // Compass events arrive many times a second; only redraw for a visible change.
    if (!wasFresh || Double.isNaN(mDrawnNorth) || Math.abs(angleDiff(north, mDrawnNorth)) > Math.toRadians(1.5))
      mHost.postInvalidateOnAnimation();
  }

  private boolean isFresh()
  {
    return mLastCompass != 0 && SystemClock.elapsedRealtime() - mLastCompass < STALE_MS;
  }

  void draw(@NonNull Canvas canvas, @NonNull MapViewport viewport)
  {
    if (!isFresh())
      return;
    final int mode = LocationState.getMode();
    if (mode == LocationState.PENDING_POSITION || mode == LocationState.NOT_FOLLOW_NO_POSITION)
      return;
    // The map shows its own arrow while navigating.
    if (RoutingController.get().isNavigating())
      return;
    final Location location = MwmApplication.from(mHost.getContext()).getLocationHelper().getSavedLocation();
    if (location == null)
      return;

    final double mx = location.getLongitude();
    final double my = MapViewport.latToY(location.getLatitude());
    final float px = (float) viewport.toPixelX(mx, my);
    final float py = (float) viewport.toPixelY(mx, my);
    if (px < -mLength || py < -mLength || px > canvas.getWidth() + mLength || py > canvas.getHeight() + mLength)
      return;
    // Project a short step along the heading to get its direction on screen, whatever the map's rotation.
    final double step = 1e-4;
    final double hx = viewport.toPixelX(mx + step * Math.sin(mNorth), my + step * Math.cos(mNorth)) - px;
    final double hy = viewport.toPixelY(mx + step * Math.sin(mNorth), my + step * Math.cos(mNorth)) - py;
    if (hx == 0 && hy == 0)
      return;
    final float screenAngle = (float) Math.toDegrees(Math.atan2(hy, hx));

    mPath.reset();
    mPath.moveTo(0, 0);
    mPath.arcTo(-mLength, -mLength, mLength, mLength, -HALF_ANGLE, 2 * HALF_ANGLE, false);
    mPath.close();
    canvas.save();
    canvas.translate(px, py);
    canvas.rotate(screenAngle);
    canvas.drawPath(mPath, mPaint);
    canvas.restore();
    mDrawnNorth = mNorth;
  }

  private static double angleDiff(double a, double b)
  {
    double d = a - b;
    while (d > Math.PI)
      d -= 2 * Math.PI;
    while (d < -Math.PI)
      d += 2 * Math.PI;
    return d;
  }
}
