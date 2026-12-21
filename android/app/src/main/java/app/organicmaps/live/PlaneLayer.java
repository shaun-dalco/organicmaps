package app.organicmaps.live;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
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
 * between polls from ground speed and track so planes move smoothly. Tapping a plane opens a drawer with its flight
 * (adsbdb.com), aircraft and photo (planespotters.net), and draws its trail and route.
 */
final class PlaneLayer extends LiveLayer implements LiveInfoSheet.Listener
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
  private static final int MAX_TRAIL_POINTS = 600;

  private static final class Plane
  {
    String hex = "";
    String callsign = "";
    String type = "";
    String registration = "";
    String squawk = "";
    String category = "";
    double lat;
    double lon;
    double track = Double.NaN;
    double groundSpeedKt = Double.NaN;
    int altitudeFt = Integer.MIN_VALUE;
    int geoAltitudeFt = Integer.MIN_VALUE;
    int verticalRateFpm = Integer.MIN_VALUE;
    int selectedAltitudeFt = Integer.MIN_VALUE;
    boolean onGround;
    String emergency = "";
    /** uptimeMillis at which (lat, lon) was the plane's position. */
    long positionTimeMs;
  }

  /** Flight and aircraft facts looked up once per selection. */
  private static final class Lookup
  {
    String airline = "";
    String flightIata = "";
    String originName = "";
    String originCode = "";
    double originLat = Double.NaN;
    double originLon = Double.NaN;
    String destName = "";
    String destCode = "";
    double destLat = Double.NaN;
    double destLon = Double.NaN;
    String aircraftType = "";
    String manufacturer = "";
    String owner = "";
    @Nullable
    Bitmap photo;
    String photoCredit = "";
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
  private final Paint mTrailPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mRoute = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path mShape = new Path();
  private final Path mPath = new Path();
  private final float mDensity;
  @Nullable
  private ScheduledFuture<?> mPoll;
  private long mGeneration;

  @Nullable
  private String mSelectedHex;
  /** Mercator x, y pairs of where the selected plane has been while selected. */
  private final List<double[]> mTrail = new ArrayList<>();
  @Nullable
  private Lookup mLookup;
  private long mSelectionGeneration;
  @Nullable
  private LiveInfoSheet mSheet;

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
    mTrailPaint.setStyle(Paint.Style.STROKE);
    mTrailPaint.setStrokeWidth(3 * mDensity);
    mTrailPaint.setStrokeCap(Paint.Cap.ROUND);
    mTrailPaint.setStrokeJoin(Paint.Join.ROUND);
    mRoute.setStyle(Paint.Style.STROKE);
    mRoute.setStrokeWidth(2 * mDensity);
    mRoute.setColor(Color.argb(180, 0x30, 0x30, 0x30));
    mRoute.setPathEffect(new DashPathEffect(new float[] {8 * mDensity, 6 * mDensity}, 0));
    mHalo.setStyle(Paint.Style.STROKE);
    mHalo.setStrokeWidth(3 * mDensity);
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
    clearSelection(true);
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
    final double a =
        Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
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
        onPlanesUpdated();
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
      p.squawk = o.optString("squawk", "");
      p.category = o.optString("category", "");
      p.emergency = o.optString("emergency", "");
      p.lat = o.getDouble("lat");
      p.lon = o.getDouble("lon");
      p.track = o.optDouble("track", o.optDouble("true_heading", Double.NaN));
      p.groundSpeedKt = o.optDouble("gs", Double.NaN);
      final Object alt = o.opt("alt_baro");
      if (alt instanceof Number)
        p.altitudeFt = ((Number) alt).intValue();
      else if ("ground".equals(alt))
        p.onGround = true;
      if (o.has("alt_geom"))
        p.geoAltitudeFt = o.optInt("alt_geom");
      if (o.has("baro_rate"))
        p.verticalRateFpm = o.optInt("baro_rate");
      else if (o.has("geom_rate"))
        p.verticalRateFpm = o.optInt("geom_rate");
      if (o.has("nav_altitude_mcp"))
        p.selectedAltitudeFt = o.optInt("nav_altitude_mcp");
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

  @Nullable
  private Plane findPlane(@Nullable String hex)
  {
    if (hex == null)
      return null;
    for (Plane p : mPlanes)
      if (p.hex.equals(hex))
        return p;
    return null;
  }

  @Override
  void draw(@NonNull Canvas canvas, @NonNull MapViewport viewport)
  {
    final List<Plane> planes = mPlanes;
    final long now = SystemClock.uptimeMillis();
    final double[] pos = new double[2];
    final Plane selected = findPlane(mSelectedHex);
    if (mSelectedHex != null)
      drawSelectionPaths(canvas, viewport, selected, now);
    if (planes.isEmpty())
      return;
    final float north = (float) viewport.northDegrees();
    final boolean labels = viewport.pixelsPerUnit() > 150;
    final int w = canvas.getWidth();
    final int h = canvas.getHeight();
    final float margin = 40 * mDensity;
    for (Plane p : planes)
    {
      if (p == selected)
        continue;
      drawPlane(canvas, viewport, p, now, pos, north, labels, w, h, margin, false);
    }
    if (selected != null)
      drawPlane(canvas, viewport, selected, now, pos, north, true, w, h, margin, true);
  }

  private void drawPlane(@NonNull Canvas canvas, @NonNull MapViewport viewport, @NonNull Plane p, long now,
                         @NonNull double[] pos, float north, boolean labels, int w, int h, float margin,
                         boolean selected)
  {
    positionAt(p, now, pos);
    final float px = (float) viewport.toPixelX(pos[0], pos[1]);
    final float py = (float) viewport.toPixelY(pos[0], pos[1]);
    if (px < -margin || py < -margin || px > w + margin || py > h + margin)
      return;
    final int color = altitudeColor(p);
    if (selected)
    {
      mHalo.setColor(color);
      mHalo.setAlpha(120);
      canvas.drawCircle(px, py, 20 * mDensity, mHalo);
    }
    mFill.setColor(color);
    canvas.save();
    canvas.translate(px, py);
    if (!Double.isNaN(p.track))
      canvas.rotate(north + (float) p.track);
    if (p.onGround)
      canvas.scale(0.7f, 0.7f);
    else if (selected)
      canvas.scale(1.3f, 1.3f);
    canvas.drawPath(mShape, mOutline);
    canvas.drawPath(mShape, mFill);
    canvas.restore();
    if (labels && !p.onGround && !p.callsign.isEmpty())
    {
      final float ty = py + (selected ? 28 : 22) * mDensity;
      canvas.drawText(p.callsign, px, ty, mTextHalo);
      canvas.drawText(p.callsign, px, ty, mText);
    }
  }

  private void drawSelectionPaths(@NonNull Canvas canvas, @NonNull MapViewport viewport, @Nullable Plane selected,
                                  long now)
  {
    final Lookup lookup = mLookup;
    final double[] pos = new double[2];
    if (selected != null)
      positionAt(selected, now, pos);
    // Dashed great-circle legs: origin to the plane's trail start, and plane to destination.
    if (lookup != null && selected != null)
    {
      if (!Double.isNaN(lookup.originLat) && !mTrail.isEmpty())
      {
        final double[] first = mTrail.get(0);
        drawGreatCircle(canvas, viewport, lookup.originLat, lookup.originLon, MapViewport.yToLat(first[1]), first[0]);
      }
      if (!Double.isNaN(lookup.destLat))
        drawGreatCircle(canvas, viewport, MapViewport.yToLat(pos[1]), pos[0], lookup.destLat, lookup.destLon);
    }
    if (mTrail.size() >= 2 || (mTrail.size() == 1 && selected != null))
    {
      mPath.reset();
      for (int i = 0; i < mTrail.size(); ++i)
      {
        final double[] p = mTrail.get(i);
        final float px = (float) viewport.toPixelX(p[0], p[1]);
        final float py = (float) viewport.toPixelY(p[0], p[1]);
        if (i == 0)
          mPath.moveTo(px, py);
        else
          mPath.lineTo(px, py);
      }
      if (selected != null)
        mPath.lineTo((float) viewport.toPixelX(pos[0], pos[1]), (float) viewport.toPixelY(pos[0], pos[1]));
      mTrailPaint.setColor(selected != null ? altitudeColor(selected) : Color.GRAY);
      canvas.drawPath(mPath, mTrailPaint);
    }
  }

  private void drawGreatCircle(@NonNull Canvas canvas, @NonNull MapViewport viewport, double lat1, double lon1,
                               double lat2, double lon2)
  {
    final double p1 = Math.toRadians(lat1);
    final double l1 = Math.toRadians(lon1);
    final double p2 = Math.toRadians(lat2);
    final double l2 = Math.toRadians(lon2);
    final double d = distanceMeters(lat1, lon1, lat2, lon2) / EARTH_RADIUS_M;
    final int steps = Math.max(2, (int) Math.ceil(Math.toDegrees(d) * 2));
    mPath.reset();
    for (int i = 0; i <= steps; ++i)
    {
      double lat;
      double lon;
      if (d < 1e-9)
      {
        lat = lat1;
        lon = lon1;
      }
      else
      {
        final double f = i / (double) steps;
        final double a = Math.sin((1 - f) * d) / Math.sin(d);
        final double b = Math.sin(f * d) / Math.sin(d);
        final double x = a * Math.cos(p1) * Math.cos(l1) + b * Math.cos(p2) * Math.cos(l2);
        final double y = a * Math.cos(p1) * Math.sin(l1) + b * Math.cos(p2) * Math.sin(l2);
        final double z = a * Math.sin(p1) + b * Math.sin(p2);
        lat = Math.toDegrees(Math.atan2(z, Math.sqrt(x * x + y * y)));
        lon = Math.toDegrees(Math.atan2(y, x));
      }
      final double my = MapViewport.latToY(lat);
      final float px = (float) viewport.toPixelX(lon, my);
      final float py = (float) viewport.toPixelY(lon, my);
      if (i == 0)
        mPath.moveTo(px, py);
      else
        mPath.lineTo(px, py);
    }
    canvas.drawPath(mPath, mRoute);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Selection

  @Nullable
  @Override
  Runnable tapAction(@NonNull MapViewport viewport, float x, float y)
  {
    final long now = SystemClock.uptimeMillis();
    final double[] pos = new double[2];
    Plane best = null;
    double bestDist = Math.pow(22 * mDensity, 2);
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
    final Plane plane = best;
    return () -> select(plane);
  }

  private void select(@NonNull Plane plane)
  {
    clearSelection(false);
    mSelectedHex = plane.hex;
    final double[] pos = new double[2];
    positionAt(plane, SystemClock.uptimeMillis(), pos);
    mTrail.add(pos);
    mSheet = mHost.infoSheet();
    if (mSheet != null)
      mSheet.open(this, false);
    updateSheet();
    final long selection = ++mSelectionGeneration;
    final String callsign = plane.callsign;
    final String hex = plane.hex;
    mHost.executor().execute(() -> {
      final Lookup lookup = lookup(callsign, hex);
      mHost.post(() -> {
        if (selection != mSelectionGeneration)
          return;
        mLookup = lookup;
        updateSheet();
        mHost.invalidate();
      });
    });
    mHost.invalidate();
  }

  @WorkerThread
  @NonNull
  private static Lookup lookup(@NonNull String callsign, @NonNull String hex)
  {
    final Lookup l = new Lookup();
    if (!callsign.isEmpty())
    {
      try
      {
        final JSONObject route = new JSONObject(new String(Http.get("https://api.adsbdb.com/v0/callsign/" + callsign),
                                                           StandardCharsets.UTF_8))
                                     .getJSONObject("response")
                                     .getJSONObject("flightroute");
        final JSONObject airline = route.optJSONObject("airline");
        if (airline != null)
          l.airline = airline.optString("name", "");
        l.flightIata = route.optString("callsign_iata", "");
        final JSONObject o = route.optJSONObject("origin");
        if (o != null)
        {
          l.originName = o.optString("municipality", o.optString("name", ""));
          l.originCode = o.optString("iata_code", o.optString("icao_code", ""));
          l.originLat = o.optDouble("latitude", Double.NaN);
          l.originLon = o.optDouble("longitude", Double.NaN);
        }
        final JSONObject d = route.optJSONObject("destination");
        if (d != null)
        {
          l.destName = d.optString("municipality", d.optString("name", ""));
          l.destCode = d.optString("iata_code", d.optString("icao_code", ""));
          l.destLat = d.optDouble("latitude", Double.NaN);
          l.destLon = d.optDouble("longitude", Double.NaN);
        }
      }
      catch (Exception e)
      {
        Logger.i(TAG, "No route for " + callsign + ": " + e.getMessage());
      }
    }
    if (!hex.isEmpty())
    {
      try
      {
        final JSONObject a = new JSONObject(new String(Http.get("https://api.adsbdb.com/v0/aircraft/" + hex),
                                                       StandardCharsets.UTF_8))
                                 .getJSONObject("response")
                                 .getJSONObject("aircraft");
        l.aircraftType = a.optString("type", "");
        l.manufacturer = a.optString("manufacturer", "");
        l.owner = a.optString("registered_owner", "");
      }
      catch (Exception e)
      {
        Logger.i(TAG, "No aircraft record for " + hex + ": " + e.getMessage());
      }
      try
      {
        final JSONArray photos = new JSONObject(new String(Http.get("https://api.planespotters.net/pub/photos/hex/" + hex),
                                                           StandardCharsets.UTF_8))
                                     .optJSONArray("photos");
        if (photos != null && photos.length() > 0)
        {
          final JSONObject photo = photos.getJSONObject(0);
          final JSONObject large = photo.optJSONObject("thumbnail_large");
          final JSONObject small = photo.optJSONObject("thumbnail");
          final JSONObject img = large != null ? large : small;
          if (img != null)
          {
            final byte[] data = Http.get(img.getString("src"));
            l.photo = BitmapFactory.decodeByteArray(data, 0, data.length);
            l.photoCredit = "Photo © " + photo.optString("photographer", "unknown") + " / planespotters.net";
          }
        }
      }
      catch (Exception e)
      {
        Logger.i(TAG, "No photo for " + hex + ": " + e.getMessage());
      }
    }
    return l;
  }

  private void onPlanesUpdated()
  {
    if (mSelectedHex == null)
      return;
    final Plane p = findPlane(mSelectedHex);
    if (p != null)
    {
      final double[] pos = {p.lon, MapViewport.latToY(p.lat)};
      if (mTrail.size() >= MAX_TRAIL_POINTS)
        mTrail.remove(0);
      mTrail.add(pos);
    }
    updateSheet();
  }

  @Override
  public void onSheetClosed()
  {
    clearSelection(false);
    mHost.invalidate();
  }

  private void clearSelection(boolean closeSheet)
  {
    ++mSelectionGeneration;
    mSelectedHex = null;
    mLookup = null;
    mTrail.clear();
    if (closeSheet && mSheet != null && mSheet.isOwnedBy(this))
      mSheet.hide();
  }

  private void updateSheet()
  {
    final LiveInfoSheet sheet = mSheet;
    if (sheet == null || mSelectedHex == null || !sheet.isOwnedBy(this))
      return;
    final Plane p = findPlane(mSelectedHex);
    final Lookup l = mLookup;
    final String callsign = p != null && !p.callsign.isEmpty() ? p.callsign : mSelectedHex.toUpperCase(Locale.US);
    String title = callsign;
    if (l != null && !l.flightIata.isEmpty() && !l.flightIata.equals(callsign))
      title += " / " + l.flightIata;
    String subtitle = "";
    if (l != null && !l.originCode.isEmpty() && !l.destCode.isEmpty())
      subtitle = l.originName + " (" + l.originCode + ") → " + l.destName + " (" + l.destCode + ")";
    else if (p == null)
      subtitle = "Out of range";
    sheet.setHeader(p != null && !p.type.isEmpty() ? p.type : "✈", p != null ? altitudeColor(p) : Color.GRAY, title,
                    subtitle);

    final List<LiveInfoSheet.DetailRow> rows = new ArrayList<>();
    if (l != null && !l.airline.isEmpty())
      rows.add(new LiveInfoSheet.DetailRow("Airline", l.airline));
    if (p != null)
    {
      if (p.onGround)
        rows.add(new LiveInfoSheet.DetailRow("Altitude", "On the ground"));
      else if (p.altitudeFt != Integer.MIN_VALUE)
        rows.add(new LiveInfoSheet.DetailRow(
            "Altitude", String.format(Locale.US, "%,d ft (%,d m)", p.altitudeFt, Math.round(p.altitudeFt * 0.3048))));
      if (p.verticalRateFpm != Integer.MIN_VALUE && !p.onGround)
      {
        final String trend = Math.abs(p.verticalRateFpm) < 200 ? "Level"
                             : p.verticalRateFpm > 0           ? "Climbing"
                                                               : "Descending";
        rows.add(new LiveInfoSheet.DetailRow("Vertical speed",
                                             String.format(Locale.US, "%s, %+,d ft/min", trend, p.verticalRateFpm)));
      }
      if (p.selectedAltitudeFt != Integer.MIN_VALUE && !p.onGround)
        rows.add(new LiveInfoSheet.DetailRow("Cleared to", String.format(Locale.US, "%,d ft", p.selectedAltitudeFt)));
      if (!Double.isNaN(p.groundSpeedKt))
        rows.add(new LiveInfoSheet.DetailRow("Ground speed", String.format(Locale.US, "%d kt (%d km/h)",
                                                                           Math.round(p.groundSpeedKt),
                                                                           Math.round(p.groundSpeedKt * 1.852))));
      if (!Double.isNaN(p.track))
        rows.add(new LiveInfoSheet.DetailRow("Heading", String.format(Locale.US, "%03d°", Math.round(p.track) % 360)));
      if (l != null && !Double.isNaN(l.destLat) && !p.onGround)
      {
        final double km = distanceMeters(p.lat, p.lon, l.destLat, l.destLon) / 1000;
        String value = String.format(Locale.US, "%,d km", Math.round(km));
        if (!Double.isNaN(p.groundSpeedKt) && p.groundSpeedKt > 60)
          value += String.format(Locale.US, " · about %d min", Math.round(km / (p.groundSpeedKt * 1.852) * 60));
        rows.add(new LiveInfoSheet.DetailRow("To destination", value));
      }
    }
    String aircraft = l != null && !l.aircraftType.isEmpty()
                        ? (l.manufacturer.isEmpty() ? "" : l.manufacturer + " ") + l.aircraftType
                        : p != null ? p.type : "";
    if (!aircraft.isEmpty())
      rows.add(new LiveInfoSheet.DetailRow("Aircraft", aircraft));
    if (p != null && !p.registration.isEmpty())
      rows.add(new LiveInfoSheet.DetailRow("Registration", p.registration));
    if (l != null && !l.owner.isEmpty())
      rows.add(new LiveInfoSheet.DetailRow("Operator", l.owner));
    if (p != null)
    {
      if (!p.squawk.isEmpty())
        rows.add(new LiveInfoSheet.DetailRow("Squawk", p.squawk));
      if (!p.emergency.isEmpty() && !"none".equals(p.emergency))
        rows.add(new LiveInfoSheet.DetailRow("Emergency", p.emergency));
    }
    rows.add(new LiveInfoSheet.DetailRow("ICAO address", mSelectedHex.toUpperCase(Locale.US)));
    if (l == null)
      rows.add(new LiveInfoSheet.DetailRow("Flight", "Looking up…"));
    sheet.setDetails(rows);
    if (l != null)
      sheet.setPhoto(l.photo, l.photoCredit);
  }
}
