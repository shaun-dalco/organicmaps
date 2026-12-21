package app.organicmaps.live;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.sdk.overlay.LiveLayers;
import app.organicmaps.sdk.overlay.MapViewport;
import app.organicmaps.sdk.util.log.Logger;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Live GPS positions of Melbourne metro trains and Yarra Trams from Transport Victoria's GTFS-Realtime feeds. */
final class TransitLayer extends LiveLayer
{
  private static final String TAG = TransitLayer.class.getSimpleName();
  private static final String BASE_URL =
      "https://api.opendata.transport.vic.gov.au/opendata/public-transport/gtfs/realtime/v1/";
  private static final String METRO_URL = BASE_URL + "metro/vehicle-positions";
  private static final String TRAM_URL = BASE_URL + "tram/vehicle-positions";
  private static final long POLL_SECONDS = 10;
  private static final long MOVE_ANIMATION_MS = 2500;
  /** Vehicles that have not reported for this long are dropped. */
  private static final long STALE_SECONDS = 10 * 60;

  private enum Kind
  {
    TRAIN,
    TRAM
  }

  private static final class Tracked
  {
    Kind kind;
    String routeCode = "";
    String vehicleId = "";
    String label = "";
    double fromX;
    double fromY;
    double x;
    double y;
    long moveStartMs;
    float bearing = Float.NaN;
    long timestamp;
    long lastSeenPoll;

    double currentX(long now)
    {
      final double t = progress(now);
      return fromX + (x - fromX) * t;
    }

    double currentY(long now)
    {
      final double t = progress(now);
      return fromY + (y - fromY) * t;
    }

    double progress(long now)
    {
      final double t = (now - moveStartMs) / (double) MOVE_ANIMATION_MS;
      if (t >= 1)
        return 1;
      // Ease out so vehicles settle gently into their reported position.
      return 1 - (1 - t) * (1 - t);
    }
  }

  private final Map<String, Tracked> mVehicles = new HashMap<>();
  private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path mArrow = new Path();
  private final RectF mRect = new RectF();
  private final float mDensity;
  @Nullable
  private ScheduledFuture<?> mPoll;
  private long mGeneration;
  private long mPollCount;
  private boolean mKeyRejected;

  TransitLayer(@NonNull LiveOverlayView host)
  {
    super(host);
    mDensity = host.getResources().getDisplayMetrics().density;
    mStroke.setStyle(Paint.Style.STROKE);
    mStroke.setColor(Color.WHITE);
    mStroke.setStrokeWidth(1.5f * mDensity);
    mText.setColor(Color.WHITE);
    mText.setTextAlign(Paint.Align.CENTER);
    mText.setFakeBoldText(true);
    mText.setTextSize(10 * mDensity);
  }

  @Override
  protected void onStart()
  {
    final Context context = mHost.getContext();
    final String key = LiveLayers.getTransportVicKey(context);
    if (key == null)
      return;
    mKeyRejected = false;
    final long generation = ++mGeneration;
    mPoll = mHost.executor().scheduleWithFixedDelay(() -> poll(key, generation), 0, POLL_SECONDS, TimeUnit.SECONDS);
  }

  @Override
  protected void onStop()
  {
    ++mGeneration;
    if (mPoll != null)
      mPoll.cancel(false);
    mPoll = null;
    mVehicles.clear();
  }

  private void poll(@NonNull String key, long generation)
  {
    try
    {
      final List<GtfsRealtime.Vehicle> trains = GtfsRealtime.parseVehicles(Http.get(METRO_URL, "KeyId", key));
      final List<GtfsRealtime.Vehicle> trams = GtfsRealtime.parseVehicles(Http.get(TRAM_URL, "KeyId", key));
      mHost.post(() -> {
        if (generation != mGeneration)
          return;
        ++mPollCount;
        update(trains, Kind.TRAIN);
        update(trams, Kind.TRAM);
        prune();
        mHost.postInvalidateOnAnimation();
      });
    }
    catch (Http.HttpException e)
    {
      Logger.w(TAG, "Feed request failed", e);
      if (e.code == 401 || e.code == 403)
        mHost.post(() -> onKeyRejected(generation));
    }
    catch (Exception e)
    {
      Logger.w(TAG, "Feed request failed", e);
    }
  }

  private void onKeyRejected(long generation)
  {
    if (generation != mGeneration || mKeyRejected)
      return;
    mKeyRejected = true;
    final Context context = mHost.getContext();
    Toast.makeText(context, R.string.live_transit_key_invalid, Toast.LENGTH_LONG).show();
    LiveLayers.setTransportVicKey(context, null);
    LiveLayers.setEnabled(context, LiveLayers.Layer.TRANSIT, false);
  }

  private void update(@NonNull List<GtfsRealtime.Vehicle> vehicles, @NonNull Kind kind)
  {
    final long now = SystemClock.uptimeMillis();
    final long nowSeconds = System.currentTimeMillis() / 1000;
    for (GtfsRealtime.Vehicle v : vehicles)
    {
      if (v.timestamp > 0 && nowSeconds - v.timestamp > STALE_SECONDS)
        continue;
      final String key = kind.name() + ':' + (v.id.isEmpty() ? v.tripId : v.id);
      final double x = v.lon;
      final double y = MapViewport.latToY(v.lat);
      Tracked t = mVehicles.get(key);
      if (t == null)
      {
        t = new Tracked();
        t.kind = kind;
        t.fromX = t.x = x;
        t.fromY = t.y = y;
        t.moveStartMs = now - MOVE_ANIMATION_MS;
        mVehicles.put(key, t);
      }
      else if (t.x != x || t.y != y)
      {
        t.fromX = t.currentX(now);
        t.fromY = t.currentY(now);
        t.x = x;
        t.y = y;
        t.moveStartMs = now;
      }
      t.routeCode = routeCode(v.routeId);
      t.vehicleId = v.id;
      t.label = v.label;
      if (!Float.isNaN(v.bearing))
        t.bearing = v.bearing;
      t.timestamp = v.timestamp;
      t.lastSeenPoll = mPollCount;
    }
  }

  private void prune()
  {
    final long nowSeconds = System.currentTimeMillis() / 1000;
    final Iterator<Tracked> it = mVehicles.values().iterator();
    while (it.hasNext())
    {
      final Tracked t = it.next();
      if (t.lastSeenPoll != mPollCount || (t.timestamp > 0 && nowSeconds - t.timestamp > STALE_SECONDS))
        it.remove();
    }
  }

  /** "aus:vic:vic-02-LIL:" -> "LIL", "aus:vic:vic-03-67:" -> "67". */
  @NonNull
  static String routeCode(@NonNull String routeId)
  {
    String s = routeId.endsWith(":") ? routeId.substring(0, routeId.length() - 1) : routeId;
    final int dash = s.lastIndexOf('-');
    return dash >= 0 ? s.substring(dash + 1) : s;
  }

  @Override
  void draw(@NonNull Canvas canvas, @NonNull MapViewport viewport)
  {
    if (mVehicles.isEmpty())
      return;
    final long now = SystemClock.uptimeMillis();
    final double ppu = viewport.pixelsPerUnit();
    // Around 1 pixel per 3 m: show labels. Zoomed far out: small dots only.
    final boolean detailed = ppu > 2500;
    final boolean tiny = ppu < 300;
    final float north = (float) viewport.northDegrees();
    final int w = canvas.getWidth();
    final int h = canvas.getHeight();
    final float margin = 30 * mDensity;
    boolean animating = false;

    // Trams first so trains, which are fewer and faster, stay on top.
    for (Kind pass : Kind.values())
    {
      final Kind kind = pass == Kind.TRAIN ? Kind.TRAM : Kind.TRAIN;
      for (Tracked t : mVehicles.values())
      {
        if (t.kind != kind)
          continue;
        if (t.progress(now) < 1)
          animating = true;
        final double mx = t.currentX(now);
        final double my = t.currentY(now);
        final float px = (float) viewport.toPixelX(mx, my);
        final float py = (float) viewport.toPixelY(mx, my);
        if (px < -margin || py < -margin || px > w + margin || py > h + margin)
          continue;
        if (kind == Kind.TRAIN)
          drawTrain(canvas, t, px, py, north, detailed, tiny);
        else
          drawTram(canvas, t, px, py, detailed, tiny);
      }
    }
    if (animating)
      mHost.postInvalidateOnAnimation();
  }

  private void drawTrain(@NonNull Canvas canvas, @NonNull Tracked t, float px, float py, float north,
                         boolean detailed, boolean tiny)
  {
    mFill.setColor(MelbourneLines.trainColor(t.routeCode));
    if (tiny)
    {
      canvas.drawCircle(px, py, 3.5f * mDensity, mFill);
      return;
    }
    final float r = 9 * mDensity;
    if (!Float.isNaN(t.bearing))
    {
      canvas.save();
      canvas.rotate(north + t.bearing, px, py);
      mArrow.reset();
      mArrow.moveTo(px, py - r - 6 * mDensity);
      mArrow.lineTo(px - 5 * mDensity, py - r + 1 * mDensity);
      mArrow.lineTo(px + 5 * mDensity, py - r + 1 * mDensity);
      mArrow.close();
      canvas.drawPath(mArrow, mFill);
      canvas.restore();
    }
    if (detailed)
    {
      final String text = t.routeCode;
      final float halfW = Math.max(r, mText.measureText(text) / 2 + 5 * mDensity);
      mRect.set(px - halfW, py - r, px + halfW, py + r);
      canvas.drawRoundRect(mRect, r, r, mFill);
      canvas.drawRoundRect(mRect, r, r, mStroke);
      canvas.drawText(text, px, py - (mText.ascent() + mText.descent()) / 2, mText);
    }
    else
    {
      canvas.drawCircle(px, py, r * 0.7f, mFill);
      canvas.drawCircle(px, py, r * 0.7f, mStroke);
    }
  }

  private void drawTram(@NonNull Canvas canvas, @NonNull Tracked t, float px, float py, boolean detailed, boolean tiny)
  {
    mFill.setColor(MelbourneLines.TRAM_GREEN);
    if (tiny)
    {
      canvas.drawCircle(px, py, 2.5f * mDensity, mFill);
      return;
    }
    final float r = (detailed ? 8 : 5) * mDensity;
    mRect.set(px - r, py - r, px + r, py + r);
    canvas.drawRoundRect(mRect, 3 * mDensity, 3 * mDensity, mFill);
    canvas.drawRoundRect(mRect, 3 * mDensity, 3 * mDensity, mStroke);
    if (detailed)
      canvas.drawText(t.routeCode, px, py - (mText.ascent() + mText.descent()) / 2, mText);
  }

  @Nullable
  @Override
  String hitTest(@NonNull MapViewport viewport, float x, float y)
  {
    final long now = SystemClock.uptimeMillis();
    final float radius = 18 * mDensity;
    Tracked best = null;
    double bestDist = radius * radius;
    for (Tracked t : mVehicles.values())
    {
      final double mx = t.currentX(now);
      final double my = t.currentY(now);
      final double dx = viewport.toPixelX(mx, my) - x;
      final double dy = viewport.toPixelY(mx, my) - y;
      final double d = dx * dx + dy * dy;
      if (d < bestDist)
      {
        bestDist = d;
        best = t;
      }
    }
    if (best == null)
      return null;
    final long age = Math.max(0, System.currentTimeMillis() / 1000 - best.timestamp);
    final String ago = best.timestamp > 0 ? String.format(Locale.US, " · GPS %ds ago", age) : "";
    if (best.kind == Kind.TRAIN)
      return MelbourneLines.trainLineName(best.routeCode) + " line train" + ago;
    final String tramClass = best.label.isEmpty() ? "" : " (" + best.label + " class #" + best.vehicleId + ")";
    return "Route " + best.routeCode + " tram" + tramClass + ago;
  }
}
