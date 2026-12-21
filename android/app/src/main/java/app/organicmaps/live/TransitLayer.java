package app.organicmaps.live;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.TextUtils;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.sdk.overlay.LiveLayers;
import app.organicmaps.sdk.overlay.MapViewport;
import app.organicmaps.sdk.util.log.Logger;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Live GPS positions of Melbourne metro trains and Yarra Trams from Transport Victoria's GTFS-Realtime feeds. Tapping
 * a vehicle draws its route and opens a drawer with its stops and live times.
 */
final class TransitLayer extends LiveLayer implements LiveInfoSheet.Listener
{
  private static final String TAG = TransitLayer.class.getSimpleName();
  private static final String BASE_URL =
      "https://api.opendata.transport.vic.gov.au/opendata/public-transport/gtfs/realtime/v1/";
  private static final long POLL_SECONDS = 10;
  private static final long TRIP_UPDATE_SECONDS = 20;
  private static final long MOVE_ANIMATION_MS = 2500;
  /** Vehicles that have not reported for this long are dropped. */
  private static final long STALE_SECONDS = 10 * 60;
  private static final TimeZone MELBOURNE = TimeZone.getTimeZone("Australia/Melbourne");

  private enum Kind
  {
    TRAIN("metro"),
    TRAM("tram");

    final String feed;

    Kind(String feed)
    {
      this.feed = feed;
    }
  }

  private static final class Tracked
  {
    String key;
    Kind kind;
    String routeCode = "";
    String vehicleId = "";
    String label = "";
    String tripId = "";
    String startDate = "";
    int currentStopSequence = -1;
    int currentStatus = -1;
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
      return fromX + (x - fromX) * progress(now);
    }

    double currentY(long now)
    {
      return fromY + (y - fromY) * progress(now);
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
  private final Paint mRouteCasing = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mRouteLine = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path mArrow = new Path();
  private final Path mRoutePath = new Path();
  private final RectF mRect = new RectF();
  private final float mDensity;
  @Nullable
  private ScheduledFuture<?> mPoll;
  private long mGeneration;
  private long mPollCount;
  private boolean mKeyRejected;
  @Nullable
  private String mKey;

  // Selection.
  @Nullable
  private String mSelectedKey;
  @Nullable
  private TransitDb.Trip mSelectedTrip;
  private boolean mTripLoading;
  /** Mercator x, y pairs of the selected trip's shape and stops. */
  @NonNull
  private double[] mRouteXY = new double[0];
  @NonNull
  private double[] mStopXY = new double[0];
  @Nullable
  private List<GtfsRealtime.StopUpdate> mStopUpdates;
  @Nullable
  private ScheduledFuture<?> mTripUpdatePoll;
  private long mSelectionGeneration;
  @Nullable
  private LiveInfoSheet mSheet;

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
    mRouteCasing.setStyle(Paint.Style.STROKE);
    mRouteCasing.setColor(Color.WHITE);
    mRouteCasing.setStrokeWidth(8 * mDensity);
    mRouteCasing.setStrokeCap(Paint.Cap.ROUND);
    mRouteCasing.setStrokeJoin(Paint.Join.ROUND);
    mRouteLine.set(mRouteCasing);
    mRouteLine.setStrokeWidth(5 * mDensity);
    mHalo.setStyle(Paint.Style.STROKE);
    mHalo.setStrokeWidth(3 * mDensity);
  }

  @Override
  protected void onStart()
  {
    final Context context = mHost.getContext();
    mKey = LiveLayers.getTransportVicKey(context);
    if (mKey == null)
      return;
    mKeyRejected = false;
    final long generation = ++mGeneration;
    final String key = mKey;
    mPoll = mHost.executor().scheduleWithFixedDelay(() -> poll(key, generation), 0, POLL_SECONDS, TimeUnit.SECONDS);
  }

  @Override
  protected void onStop()
  {
    ++mGeneration;
    if (mPoll != null)
      mPoll.cancel(false);
    mPoll = null;
    clearSelection(true);
    mVehicles.clear();
  }

  private void poll(@NonNull String key, long generation)
  {
    try
    {
      final List<GtfsRealtime.Vehicle> trains =
          GtfsRealtime.parseVehicles(Http.get(BASE_URL + Kind.TRAIN.feed + "/vehicle-positions", "KeyId", key));
      final List<GtfsRealtime.Vehicle> trams =
          GtfsRealtime.parseVehicles(Http.get(BASE_URL + Kind.TRAM.feed + "/vehicle-positions", "KeyId", key));
      mHost.post(() -> {
        if (generation != mGeneration)
          return;
        ++mPollCount;
        update(trains, Kind.TRAIN);
        update(trams, Kind.TRAM);
        prune();
        onSelectedVehicleUpdated();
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
        t.key = key;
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
      t.tripId = v.tripId;
      t.startDate = v.startDate;
      t.currentStopSequence = v.currentStopSequence;
      t.currentStatus = v.currentStatus;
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
    final String s = routeId.endsWith(":") ? routeId.substring(0, routeId.length() - 1) : routeId;
    final int dash = s.lastIndexOf('-');
    return dash >= 0 ? s.substring(dash + 1) : s;
  }

  private int colorOf(@NonNull Tracked t)
  {
    return t.kind == Kind.TRAIN ? MelbourneLines.trainColor(t.routeCode) : MelbourneLines.TRAM_GREEN;
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Drawing

  @Override
  void draw(@NonNull Canvas canvas, @NonNull MapViewport viewport)
  {
    final Tracked selected = mSelectedKey == null ? null : mVehicles.get(mSelectedKey);
    if (selected != null)
      drawSelectedRoute(canvas, viewport, colorOf(selected));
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

    // Trams first so trains, which are fewer and faster, stay on top; the selected vehicle last of all.
    for (Kind kind : new Kind[] {Kind.TRAM, Kind.TRAIN})
    {
      for (Tracked t : mVehicles.values())
      {
        if (t.kind != kind || t == selected)
          continue;
        animating |= drawVehicle(canvas, viewport, t, now, north, detailed, tiny, w, h, margin, false);
      }
    }
    if (selected != null)
      animating |= drawVehicle(canvas, viewport, selected, now, north, true, false, w, h, margin, true);
    if (animating)
      mHost.postInvalidateOnAnimation();
  }

  private boolean drawVehicle(@NonNull Canvas canvas, @NonNull MapViewport viewport, @NonNull Tracked t, long now,
                              float north, boolean detailed, boolean tiny, int w, int h, float margin, boolean selected)
  {
    final boolean animating = t.progress(now) < 1;
    final double mx = t.currentX(now);
    final double my = t.currentY(now);
    final float px = (float) viewport.toPixelX(mx, my);
    final float py = (float) viewport.toPixelY(mx, my);
    if (px < -margin || py < -margin || px > w + margin || py > h + margin)
      return animating;
    if (selected)
    {
      mHalo.setColor(colorOf(t));
      mHalo.setAlpha(120);
      canvas.drawCircle(px, py, 18 * mDensity, mHalo);
      mHalo.setAlpha(255);
    }
    if (t.kind == Kind.TRAIN)
      drawTrain(canvas, t, px, py, north, detailed, tiny);
    else
      drawTram(canvas, t, px, py, detailed, tiny);
    return animating;
  }

  private void drawSelectedRoute(@NonNull Canvas canvas, @NonNull MapViewport viewport, int color)
  {
    if (mRouteXY.length >= 4)
    {
      mRoutePath.reset();
      for (int i = 0; i + 1 < mRouteXY.length; i += 2)
      {
        final float px = (float) viewport.toPixelX(mRouteXY[i], mRouteXY[i + 1]);
        final float py = (float) viewport.toPixelY(mRouteXY[i], mRouteXY[i + 1]);
        if (i == 0)
          mRoutePath.moveTo(px, py);
        else
          mRoutePath.lineTo(px, py);
      }
      canvas.drawPath(mRoutePath, mRouteCasing);
      mRouteLine.setColor(color);
      canvas.drawPath(mRoutePath, mRouteLine);
    }
    if (viewport.pixelsPerUnit() < 600)
      return;
    mFill.setColor(Color.WHITE);
    mStroke.setColor(color);
    mStroke.setStrokeWidth(2.5f * mDensity);
    for (int i = 0; i + 1 < mStopXY.length; i += 2)
    {
      final float px = (float) viewport.toPixelX(mStopXY[i], mStopXY[i + 1]);
      final float py = (float) viewport.toPixelY(mStopXY[i], mStopXY[i + 1]);
      canvas.drawCircle(px, py, 4.5f * mDensity, mFill);
      canvas.drawCircle(px, py, 4.5f * mDensity, mStroke);
    }
    mStroke.setColor(Color.WHITE);
    mStroke.setStrokeWidth(1.5f * mDensity);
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

  // ---------------------------------------------------------------------------------------------------------------
  // Selection

  @Nullable
  @Override
  Runnable tapAction(@NonNull MapViewport viewport, float x, float y)
  {
    final long now = SystemClock.uptimeMillis();
    final float radius = 20 * mDensity;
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
    final String key = best.key;
    return () -> select(key);
  }

  private void select(@NonNull String key)
  {
    final Tracked t = mVehicles.get(key);
    if (t == null)
      return;
    clearSelection(false);
    mSelectedKey = key;
    mSheet = mHost.infoSheet();
    if (mSheet != null)
      mSheet.open(this, true);
    loadSelectedTrip(t);
    mHost.invalidate();
  }

  private void loadSelectedTrip(@NonNull Tracked t)
  {
    final long selection = ++mSelectionGeneration;
    final String tripId = t.tripId;
    final Kind kind = t.kind;
    mSelectedTrip = null;
    mRouteXY = new double[0];
    mStopXY = new double[0];
    mStopUpdates = null;
    mTripLoading = true;
    updateSheet();
    final Context context = mHost.getContext().getApplicationContext();
    mHost.executor().execute(() -> {
      final TransitDb.Trip trip = TransitDb.loadTrip(context, tripId);
      mHost.post(() -> {
        if (selection != mSelectionGeneration)
          return;
        mTripLoading = false;
        mSelectedTrip = trip;
        if (trip != null)
        {
          mRouteXY = toMercator(trip.shape);
          final double[] stops = new double[trip.stops.size() * 2];
          for (int i = 0; i < trip.stops.size(); ++i)
          {
            stops[2 * i] = trip.stops.get(i).lon;
            stops[2 * i + 1] = MapViewport.latToY(trip.stops.get(i).lat);
          }
          mStopXY = stops;
        }
        updateSheet();
        mHost.invalidate();
      });
    });
    if (mTripUpdatePoll != null)
      mTripUpdatePoll.cancel(false);
    final String key = mKey;
    if (key == null)
      return;
    mTripUpdatePoll = mHost.executor().scheduleWithFixedDelay(() -> {
      try
      {
        final byte[] feed = Http.get(BASE_URL + kind.feed + "/trip-updates", "KeyId", key);
        final List<GtfsRealtime.StopUpdate> updates = GtfsRealtime.parseTripUpdate(feed, tripId);
        mHost.post(() -> {
          if (selection != mSelectionGeneration)
            return;
          mStopUpdates = updates;
          updateSheet();
        });
      }
      catch (Exception e)
      {
        Logger.w(TAG, "Trip updates failed", e);
      }
    }, 0, TRIP_UPDATE_SECONDS, TimeUnit.SECONDS);
  }

  @NonNull
  private static double[] toMercator(@NonNull double[] latLon)
  {
    final double[] out = new double[latLon.length];
    for (int i = 0; i + 1 < latLon.length; i += 2)
    {
      out[i] = latLon[i + 1];
      out[i + 1] = MapViewport.latToY(latLon[i]);
    }
    return out;
  }

  private void onSelectedVehicleUpdated()
  {
    if (mSelectedKey == null)
      return;
    final Tracked t = mVehicles.get(mSelectedKey);
    if (t == null)
    {
      // The vehicle stopped reporting (end of its run); keep the drawer but there is nothing more to follow.
      updateSheet();
      return;
    }
    if (mSelectedTrip != null && !t.tripId.equals(mSelectedTrip.tripId) && !mTripLoading)
      loadSelectedTrip(t); // It started its next trip.
    else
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
    if (mTripUpdatePoll != null)
      mTripUpdatePoll.cancel(false);
    mTripUpdatePoll = null;
    mSelectedKey = null;
    mSelectedTrip = null;
    mStopUpdates = null;
    mRouteXY = new double[0];
    mStopXY = new double[0];
    if (closeSheet && mSheet != null && mSheet.isOwnedBy(this))
      mSheet.hide();
  }

  private void updateSheet()
  {
    final LiveInfoSheet sheet = mSheet;
    if (sheet == null || mSelectedKey == null || !sheet.isOwnedBy(this))
      return;
    final Tracked t = mVehicles.get(mSelectedKey);
    final TransitDb.Trip trip = mSelectedTrip;
    final Context context = mHost.getContext();
    final int color = t != null ? colorOf(t) : (trip != null && trip.routeColor != 0 ? trip.routeColor : Color.GRAY);
    final boolean train = t == null ? trip != null && trip.routeId.contains("-02-") : t.kind == Kind.TRAIN;

    final String badge = t != null ? t.routeCode : trip != null ? routeCode(trip.routeId) : "";
    String title;
    if (train)
    {
      final String line = trip != null && !trip.routeShortName.isEmpty()
                            ? trip.routeShortName
                            : MelbourneLines.trainLineName(badge);
      title = line + " line";
    }
    else
      title = "Route " + badge + " tram";
    if (trip != null && !trip.headsign.isEmpty())
      title += " to " + trip.headsign;

    final List<String> sub = new ArrayList<>();
    final Integer delay = currentDelay();
    if (delay != null)
      sub.add(delayText(delay, true));
    if (t != null)
    {
      if (!train && !t.label.isEmpty())
        sub.add(t.label + " class #" + t.vehicleId);
      if (t.timestamp > 0)
        sub.add(String.format(Locale.US, "GPS %ds ago", Math.max(0, System.currentTimeMillis() / 1000 - t.timestamp)));
    }
    else
      sub.add("No longer reporting");
    sheet.setHeader(badge, color, title, TextUtils.join(" · ", sub));

    final List<LiveInfoSheet.StopRow> rows = new ArrayList<>();
    if (trip == null)
    {
      final LiveInfoSheet.StopRow r = new LiveInfoSheet.StopRow();
      r.name = context.getString(mTripLoading ? R.string.live_info_loading : R.string.live_info_no_timetable);
      rows.add(r);
      sheet.setStops(rows, color);
      return;
    }
    buildStopRows(trip, t, rows);
    sheet.setStops(rows, color);
  }

  /** The delay at the vehicle's next stop, in seconds, or null if unknown. */
  @Nullable
  private Integer currentDelay()
  {
    final List<GtfsRealtime.StopUpdate> updates = mStopUpdates;
    if (updates == null)
      return null;
    for (GtfsRealtime.StopUpdate u : updates)
    {
      final int d = u.arrivalDelay != Integer.MIN_VALUE ? u.arrivalDelay : u.departureDelay;
      if (d != Integer.MIN_VALUE)
        return d;
    }
    return null;
  }

  private void buildStopRows(@NonNull TransitDb.Trip trip, @Nullable Tracked t,
                             @NonNull List<LiveInfoSheet.StopRow> rows)
  {
    final long midnight = serviceDayStart(t != null ? t.startDate : "");
    final long now = System.currentTimeMillis() / 1000;
    final Map<Integer, GtfsRealtime.StopUpdate> bySeq = new HashMap<>();
    int firstUpdateSeq = Integer.MAX_VALUE;
    if (mStopUpdates != null)
    {
      for (GtfsRealtime.StopUpdate u : mStopUpdates)
      {
        bySeq.put(u.stopSequence, u);
        firstUpdateSeq = Math.min(firstUpdateSeq, u.stopSequence);
      }
    }
    final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
    fmt.setTimeZone(MELBOURNE);

    // Where the vehicle is: from the feed's stop sequence, else from the first predicted stop, else by the clock.
    int nextIndex = -1;
    final int seqHint = t != null && t.currentStopSequence >= 0 ? t.currentStopSequence
                        : firstUpdateSeq != Integer.MAX_VALUE ? firstUpdateSeq
                                                              : -1;
    for (int i = 0; i < trip.stops.size() && seqHint >= 0; ++i)
    {
      if (trip.stops.get(i).sequence >= seqHint)
      {
        nextIndex = i;
        break;
      }
    }
    final boolean stoppedAtNext = t != null && t.currentStatus == 1;

    Integer delay = null;
    final long[] estimates = new long[trip.stops.size()];
    final Integer[] delays = new Integer[trip.stops.size()];
    for (int i = 0; i < trip.stops.size(); ++i)
    {
      final TransitDb.Stop s = trip.stops.get(i);
      final long scheduled = midnight + s.arrival;
      final GtfsRealtime.StopUpdate u = bySeq.get(s.sequence);
      if (u != null)
      {
        if (u.arrivalDelay != Integer.MIN_VALUE)
          delay = u.arrivalDelay;
        else if (u.departureDelay != Integer.MIN_VALUE)
          delay = u.departureDelay;
        else if (u.arrivalTime > 0)
          delay = (int) (u.arrivalTime - scheduled);
      }
      delays[i] = delay;
      estimates[i] = scheduled + (delay == null ? 0 : delay);
    }
    if (nextIndex < 0)
    {
      nextIndex = trip.stops.size();
      for (int i = 0; i < trip.stops.size(); ++i)
      {
        if (estimates[i] >= now - 30)
        {
          nextIndex = i;
          break;
        }
      }
    }

    for (int i = 0; i < trip.stops.size(); ++i)
    {
      final TransitDb.Stop s = trip.stops.get(i);
      final LiveInfoSheet.StopRow r = new LiveInfoSheet.StopRow();
      r.name = s.name;
      r.detail = s.platform.isEmpty() ? "" : "Platform " + s.platform;
      final long scheduled = midnight + s.arrival;
      r.past = i < nextIndex;
      r.current = i == nextIndex;
      final Integer d = delays[i];
      if (!r.past && d != null && Math.abs(d) >= 60)
      {
        r.time = fmt.format(new Date(estimates[i] * 1000));
        r.delay = delayText(d, false) + " (" + fmt.format(new Date(scheduled * 1000)) + ")";
        r.delayColor = d > 0 ? Color.rgb(0xD3, 0x2F, 0x2F) : Color.rgb(0x19, 0x76, 0xD2);
      }
      else
      {
        r.time = fmt.format(new Date(scheduled * 1000));
        if (!r.past && d != null)
        {
          r.delay = "on time";
          r.delayColor = Color.rgb(0x2E, 0x7D, 0x32);
        }
      }
      if (t != null)
      {
        if (i == nextIndex && stoppedAtNext)
          r.vehicleProgress = 0;
        else if (i == nextIndex - 1)
          r.vehicleProgress = 0.5f; // Between the previous stop and the next one.
      }
      rows.add(r);
    }
  }

  @NonNull
  private static String delayText(int seconds, boolean longForm)
  {
    final int minutes = Math.round(seconds / 60f);
    if (minutes == 0)
      return "On time";
    if (longForm)
      return minutes > 0 ? minutes + " min late" : -minutes + " min early";
    return minutes > 0 ? "+" + minutes + " min" : "−" + -minutes + " min";
  }

  /** Midnight in Melbourne of the GTFS service day (YYYYMMDD), or of today if unknown, in epoch seconds. */
  private static long serviceDayStart(@NonNull String yyyymmdd)
  {
    final Calendar cal = Calendar.getInstance(MELBOURNE);
    if (yyyymmdd.length() == 8)
    {
      try
      {
        cal.set(Integer.parseInt(yyyymmdd.substring(0, 4)), Integer.parseInt(yyyymmdd.substring(4, 6)) - 1,
                Integer.parseInt(yyyymmdd.substring(6, 8)));
      }
      catch (NumberFormatException ignored)
      {}
    }
    cal.set(Calendar.HOUR_OF_DAY, 0);
    cal.set(Calendar.MINUTE, 0);
    cal.set(Calendar.SECOND, 0);
    cal.set(Calendar.MILLISECOND, 0);
    return cal.getTimeInMillis() / 1000;
  }
}
