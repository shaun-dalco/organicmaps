package app.organicmaps.live;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.overlay.MapViewport;
import app.organicmaps.sdk.util.log.Logger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Live aircraft from community ADS-B networks (adsb.lol, falling back to airplanes.live). Positions are dead-reckoned
 * between polls from ground speed and track so planes move smoothly.
 */
final class PlaneLayer extends LiveLayer
{
  private static final String TAG = PlaneLayer.class.getSimpleName();
  private static final long POLL_SECONDS = 8;
  private static final long FRAME_MS = 250;
  /** Don't extrapolate further than this past the last report. */
  private static final double MAX_EXTRAPOLATION_S = 30;
  private static final double MAX_RADIUS_NM = 250;
  private static final double MIN_RADIUS_NM = 15;
  private static final double METERS_PER_NM = 1852;
  private static final double EARTH_RADIUS_M = 6_371_000;

  private static final class Plane
  {
    String hex = "";
    String callsign = "";
    String type = "";
    String registration = "";
    double lat;
    double lon;
    double track = Double.NaN;
    double groundSpeedKt = Double.NaN;
    int altitudeFt = Integer.MIN_VALUE;
    boolean onGround;
    /** uptimeMillis at which (lat, lon) was the plane's position. */
    long positionTimeMs;
  }

  private volatile double mCenterLat = Double.NaN;
  private volatile double mCenterLon = Double.NaN;
  private volatile double mRadiusNm = 50;
  @NonNull
  private List<Plane> mPlanes = new ArrayList<>();
  private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mOutline = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mTextHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path mShape = new Path();
  private final float mDensity;
  @Nullable
  private ScheduledFuture<?> mPoll;
  private long mGeneration;
  private final Runnable mTick = new Runnable() {
    @Override
    public void run()
    {
      if (!isActive())
        return;
      if (!mPlanes.isEmpty())
        mHost.invalidate();
      mHost.postDelayed(this, FRAME_MS);
    }
  };

  PlaneLayer(@NonNull LiveOverlayView host)
  {
    super(host);
    mDensity = host.getResources().getDisplayMetrics().density;
    mOutline.setStyle(Paint.Style.STROKE);
    mOutline.setColor(Color.WHITE);
    mOutline.setStrokeWidth(1.2f * mDensity);
    mOutline.setStrokeJoin(Paint.Join.ROUND);
    mText.setColor(Color.rgb(0x20, 0x20, 0x20));
    mText.setTextSize(10 * mDensity);
    mText.setTextAlign(Paint.Align.CENTER);
    mTextHalo.set(mText);
    mTextHalo.setColor(Color.WHITE);
    mTextHalo.setStyle(Paint.Style.STROKE);
    mTextHalo.setStrokeWidth(3 * mDensity);
    buildShape(11 * mDensity);
  }

  /** A simple airliner silhouette pointing up, centred on (0, 0). */
  private void buildShape(float s)
  {
    mShape.reset();
    mShape.moveTo(0, -s);
    mShape.lineTo(0.12f * s, -0.75f * s);
    mShape.lineTo(0.12f * s, -0.2f * s);
    mShape.lineTo(s, 0.25f * s);
    mShape.lineTo(s, 0.4f * s);
    mShape.lineTo(0.12f * s, 0.15f * s);
    mShape.lineTo(0.1f * s, 0.65f * s);
    mShape.lineTo(0.38f * s, 0.85f * s);
    mShape.lineTo(0.38f * s, 0.95f * s);
    mShape.lineTo(0, 0.88f * s);
    mShape.lineTo(-0.38f * s, 0.95f * s);
    mShape.lineTo(-0.38f * s, 0.85f * s);
    mShape.lineTo(-0.1f * s, 0.65f * s);
    mShape.lineTo(-0.12f * s, 0.15f * s);
    mShape.lineTo(-s, 0.4f * s);
    mShape.lineTo(-s, 0.25f * s);
    mShape.lineTo(-0.12f * s, -0.2f * s);
    mShape.lineTo(-0.12f * s, -0.75f * s);
    mShape.close();
  }

  @Override
  protected void onStart()
  {
    final long generation = ++mGeneration;
    mPoll = mHost.executor().scheduleWithFixedDelay(() -> poll(generation), 0, POLL_SECONDS, TimeUnit.SECONDS);
    mHost.postDelayed(mTick, FRAME_MS);
  }

  @Override
  protected void onStop()
  {
    ++mGeneration;
    if (mPoll != null)
      mPoll.cancel(false);
    mPoll = null;
    mHost.removeCallbacks(mTick);
    mPlanes = new ArrayList<>();
  }

  @Override
  void onViewportChanged(@NonNull MapViewport viewport)
  {
    final int w = mHost.getWidth();
    final int h = mHost.getHeight();
    if (w == 0 || h == 0)
      return;
    final double cx = viewport.toMercatorX(w / 2.0, h / 2.0);
    final double cy = viewport.toMercatorY(w / 2.0, h / 2.0);
    final double centerLat = MapViewport.yToLat(cy);
    // Radius to the screen corner, in nautical miles.
    final double cornerLat = MapViewport.yToLat(viewport.toMercatorY(0, 0));
    final double cornerLon = viewport.toMercatorX(0, 0);
    final double radius = distanceMeters(centerLat, cx, cornerLat, cornerLon) / METERS_PER_NM;
    mCenterLat = centerLat;
    mCenterLon = cx;
    mRadiusNm = Math.max(MIN_RADIUS_NM, Math.min(MAX_RADIUS_NM, radius * 1.2));
  }

  private static double distanceMeters(double lat1, double lon1, double lat2, double lon2)
  {
    final double p1 = Math.toRadians(lat1);
    final double p2 = Math.toRadians(lat2);
    final double dp = p2 - p1;
    final double dl = Math.toRadians(lon2 - lon1);
    final double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
    return 2 * EARTH_RADIUS_M * Math.asin(Math.min(1, Math.sqrt(a)));
  }

  private void poll(long generation)
  {
    final double lat = mCenterLat;
    final double lon = mCenterLon;
    if (Double.isNaN(lat))
      return;
    final int radius = (int) Math.ceil(mRadiusNm);
    final String primary =
        String.format(Locale.US, "https://api.adsb.lol/v2/lat/%.4f/lon/%.4f/dist/%d", lat, lon, radius);
    final String fallback =
        String.format(Locale.US, "https://api.airplanes.live/v2/point/%.4f/%.4f/%d", lat, lon, radius);
    byte[] body;
    try
    {
      body = Http.get(primary);
    }
    catch (Exception e)
    {
      Logger.w(TAG, "adsb.lol failed, trying airplanes.live", e);
      try
      {
        body = Http.get(fallback);
      }
      catch (Exception e2)
      {
        Logger.w(TAG, "Plane request failed", e2);
        return;
      }
    }
    final long receivedAt = SystemClock.uptimeMillis();
    try
    {
      final List<Plane> planes = parse(new String(body, StandardCharsets.UTF_8), receivedAt);
      mHost.post(() -> {
        if (generation != mGeneration)
          return;
        mPlanes = planes;
        mHost.invalidate();
      });
    }
    catch (Exception e)
    {
      Logger.w(TAG, "Bad plane data", e);
    }
  }

  @NonNull
  private static List<Plane> parse(@NonNull String json, long receivedAt) throws Exception
  {
    final JSONObject root = new JSONObject(json);
    final JSONArray ac = root.optJSONArray("ac");
    final List<Plane> result = new ArrayList<>();
    if (ac == null)
      return result;
    for (int i = 0; i < ac.length(); ++i)
    {
      final JSONObject o = ac.getJSONObject(i);
      if (!o.has("lat") || !o.has("lon"))
        continue;
      final double seenPos = o.optDouble("seen_pos", 0);
      if (seenPos > 60)
        continue;
      final Plane p = new Plane();
      p.hex = o.optString("hex", "");
      p.callsign = o.optString("flight", "").trim();
      p.type = o.optString("t", "");
      p.registration = o.optString("r", "");
      p.lat = o.getDouble("lat");
      p.lon = o.getDouble("lon");
      p.track = o.optDouble("track", o.optDouble("true_heading", Double.NaN));
      p.groundSpeedKt = o.optDouble("gs", Double.NaN);
      final Object alt = o.opt("alt_baro");
      if (alt instanceof Number)
        p.altitudeFt = ((Number) alt).intValue();
      else if ("ground".equals(alt))
        p.onGround = true;
      p.positionTimeMs = receivedAt - (long) (seenPos * 1000);
      result.add(p);
    }
    return result;
  }

  /** Writes the dead-reckoned mercator position into out[0], out[1]. */
  private static void positionAt(@NonNull Plane p, long now, @NonNull double[] out)
  {
    double lat = p.lat;
    double lon = p.lon;
    if (!p.onGround && !Double.isNaN(p.track) && !Double.isNaN(p.groundSpeedKt) && p.groundSpeedKt > 30)
    {
      final double dt = Math.min(MAX_EXTRAPOLATION_S, Math.max(0, (now - p.positionTimeMs) / 1000.0));
      final double dist = p.groundSpeedKt * METERS_PER_NM / 3600.0 * dt;
      final double brg = Math.toRadians(p.track);
      lat += Math.toDegrees(dist * Math.cos(brg) / EARTH_RADIUS_M);
      lon += Math.toDegrees(dist * Math.sin(brg) / (EARTH_RADIUS_M * Math.cos(Math.toRadians(p.lat))));
    }
    out[0] = lon;
    out[1] = MapViewport.latToY(lat);
  }

  private static int altitudeColor(@NonNull Plane p)
  {
    if (p.onGround)
      return Color.rgb(0x80, 0x80, 0x80);
    if (p.altitudeFt == Integer.MIN_VALUE)
      return Color.rgb(0x60, 0x60, 0x60);
    if (p.altitudeFt < 5_000)
      return Color.rgb(0x2E, 0x9E, 0x44);
    if (p.altitudeFt < 15_000)
      return Color.rgb(0xE0, 0x8A, 0x00);
    if (p.altitudeFt < 30_000)
      return Color.rgb(0xD0, 0x3A, 0x2F);
    return Color.rgb(0x6A, 0x3D, 0xB8);
  }

  @Override
  void draw(@NonNull Canvas canvas, @NonNull MapViewport viewport)
  {
    final List<Plane> planes = mPlanes;
    if (planes.isEmpty())
      return;
    final long now = SystemClock.uptimeMillis();
    final float north = (float) viewport.northDegrees();
    final boolean labels = viewport.pixelsPerUnit() > 150;
    final int w = canvas.getWidth();
    final int h = canvas.getHeight();
    final float margin = 40 * mDensity;
    final double[] pos = new double[2];
    for (Plane p : planes)
    {
      positionAt(p, now, pos);
      final float px = (float) viewport.toPixelX(pos[0], pos[1]);
      final float py = (float) viewport.toPixelY(pos[0], pos[1]);
      if (px < -margin || py < -margin || px > w + margin || py > h + margin)
        continue;
      mFill.setColor(altitudeColor(p));
      canvas.save();
      canvas.translate(px, py);
      if (!Double.isNaN(p.track))
        canvas.rotate(north + (float) p.track);
      if (p.onGround)
        canvas.scale(0.7f, 0.7f);
      canvas.drawPath(mShape, mOutline);
      canvas.drawPath(mShape, mFill);
      canvas.restore();
      if (labels && !p.onGround && !p.callsign.isEmpty())
      {
        final float ty = py + 22 * mDensity;
        canvas.drawText(p.callsign, px, ty, mTextHalo);
        canvas.drawText(p.callsign, px, ty, mText);
      }
    }
  }

  @Nullable
  @Override
  String hitTest(@NonNull MapViewport viewport, float x, float y)
  {
    final long now = SystemClock.uptimeMillis();
    final double[] pos = new double[2];
    Plane best = null;
    double bestDist = Math.pow(20 * mDensity, 2);
    for (Plane p : mPlanes)
    {
      positionAt(p, now, pos);
      final double dx = viewport.toPixelX(pos[0], pos[1]) - x;
      final double dy = viewport.toPixelY(pos[0], pos[1]) - y;
      final double d = dx * dx + dy * dy;
      if (d < bestDist)
      {
        bestDist = d;
        best = p;
      }
    }
    if (best == null)
      return null;
    final StringBuilder sb = new StringBuilder();
    sb.append(best.callsign.isEmpty() ? best.hex.toUpperCase(Locale.US) : best.callsign);
    if (!best.type.isEmpty())
      sb.append(" · ").append(best.type);
    if (!best.registration.isEmpty())
      sb.append(" · ").append(best.registration);
    if (best.onGround)
      sb.append(" · on ground");
    else if (best.altitudeFt != Integer.MIN_VALUE)
      sb.append(String.format(Locale.US, " · %,d ft", best.altitudeFt));
    if (!Double.isNaN(best.groundSpeedKt) && !best.onGround)
      sb.append(String.format(Locale.US, " · %d kt", Math.round(best.groundSpeedKt)));
    return sb.toString();
  }
}
