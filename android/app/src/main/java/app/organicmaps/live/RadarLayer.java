package app.organicmaps.live;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.os.SystemClock;
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.sdk.overlay.MapViewport;
import app.organicmaps.sdk.util.log.Logger;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Rain radar from RainViewer (the Bureau of Meteorology network over Australia), recoloured to the BoM palette.
 * A time slider runs from two hours ago through now (the middle) to a two-hour forecast. Between frames the rain is
 * slid along its estimated motion and cross-faded; past the newest frame it is extrapolated along that motion.
 */
final class RadarLayer extends LiveLayer
{
  private static final String TAG = RadarLayer.class.getSimpleName();
  private static final String INDEX_URL = "https://api.rainviewer.com/public/weather-maps.json";
  private static final int TILE_SIZE = 256;
  private static final int MAX_ZOOM = 7;
  private static final int MIN_ZOOM = 3;
  private static final int MAX_VISIBLE_TILES = 30;
  /** Universal Blue palette (the only one on the free tier), smoothed, with snow. Recoloured on device. */
  private static final String TILE_SUFFIX = "/2/1_1.png";
  private static final long INDEX_REFRESH_SECONDS = 5 * 60;
  private static final int RANGE_MINUTES = 120;
  /** Slider steps per minute. */
  private static final int STEPS_PER_MINUTE = 10;
  /** Playback speed: radar minutes per real second. */
  private static final double PLAY_MINUTES_PER_SECOND = 15;
  private static final int OPACITY = 205;
  /** Frames this far apart are used to estimate motion. */
  private static final long FLOW_SPAN_SECONDS = 30 * 60;
  private static final int MESH = 8;

  private static final class Frame
  {
    final long time;
    final String path;

    Frame(long time, String path)
    {
      this.time = time;
      this.path = path;
    }
  }

  private static final class TileKey
  {
    final int z;
    final int x;
    final int y;

    TileKey(int z, int x, int y)
    {
      this.z = z;
      this.x = x;
      this.y = y;
    }

    @NonNull
    String id()
    {
      return z + "/" + x + "/" + y;
    }
  }

  private final LruCache<String, Bitmap> mTiles = new LruCache<>(56 * 1024 * 1024) {
    @Override
    protected int sizeOf(String key, Bitmap value)
    {
      return value.getByteCount();
    }
  };
  private final LruCache<String, byte[]> mIntensity = new LruCache<>(400);
  private final Set<String> mPending = new HashSet<>();
  private final Set<String> mFailed = new HashSet<>();
  @NonNull
  private List<Frame> mFrames = new ArrayList<>();
  private String mTileHost = "";
  @NonNull
  private List<TileKey> mVisible = new ArrayList<>();
  @Nullable
  private ScheduledFuture<?> mIndexPoll;
  private long mGeneration;
  @Nullable
  private ExecutorService mTileExecutor;

  // Motion field.
  @NonNull
  private RadarFlow mFlow = RadarFlow.NONE;
  @Nullable
  private String mFlowInputs;
  private boolean mFlowRunning;
  private final Map<String, float[]> mMeshFlow = new HashMap<>();

  // Time slider.
  /** Selected time relative to now, in minutes. */
  private double mOffsetMinutes;
  private boolean mPlaying;
  private long mLastPlayTickMs;
  @Nullable
  private View mTimeBar;
  @Nullable
  private SeekBar mSeek;
  @Nullable
  private TextView mLabel;
  @Nullable
  private ImageButton mPlayButton;
  private final DateFormat mTimeFormat;

  private final Paint mPaintA = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
  private final Paint mPaintB = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
  private final Paint mLayerPaint = new Paint();
  private final float[] mVerts = new float[(MESH + 1) * (MESH + 1) * 2];
  private final double[] mTmp = new double[2];

  private final Runnable mRefreshLabel = new Runnable() {
    @Override
    public void run()
    {
      if (!isActive())
        return;
      updateLabel();
      mHost.postDelayed(this, 30_000);
    }
  };

  RadarLayer(@NonNull LiveOverlayView host)
  {
    super(host);
    mTimeFormat = android.text.format.DateFormat.getTimeFormat(host.getContext());
    mPaintB.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Lifecycle

  @Override
  protected void onStart()
  {
    final long generation = ++mGeneration;
    mTileExecutor = Executors.newFixedThreadPool(4);
    mIndexPoll = mHost.executor().scheduleWithFixedDelay(() -> loadIndex(generation), 0, INDEX_REFRESH_SECONDS,
                                                         TimeUnit.SECONDS);
    mOffsetMinutes = 0;
    mPlaying = false;
    bindTimeBar(true);
    mHost.postDelayed(mRefreshLabel, 30_000);
  }

  @Override
  protected void onStop()
  {
    ++mGeneration;
    if (mIndexPoll != null)
      mIndexPoll.cancel(false);
    mIndexPoll = null;
    if (mTileExecutor != null)
      mTileExecutor.shutdownNow();
    mTileExecutor = null;
    mPending.clear();
    mFailed.clear();
    mPlaying = false;
    mHost.removeCallbacks(mRefreshLabel);
    bindTimeBar(false);
  }

  private void bindTimeBar(boolean show)
  {
    if (mTimeBar == null)
    {
      mTimeBar = mHost.getRootView().findViewById(R.id.live_radar_timebar);
      if (mTimeBar == null)
        return;
      mSeek = mTimeBar.findViewById(R.id.live_radar_seek);
      mLabel = mTimeBar.findViewById(R.id.live_radar_label);
      mPlayButton = mTimeBar.findViewById(R.id.live_radar_play);
      final TextView min = mTimeBar.findViewById(R.id.live_radar_min);
      final TextView max = mTimeBar.findViewById(R.id.live_radar_max);
      min.setText(mHost.getContext().getString(R.string.live_radar_past_end, RANGE_MINUTES / 60));
      max.setText(mHost.getContext().getString(R.string.live_radar_forecast_end, RANGE_MINUTES / 60));
      mSeek.setMax(2 * RANGE_MINUTES * STEPS_PER_MINUTE);
      mSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
        @Override
        public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser)
        {
          if (!fromUser)
            return;
          mOffsetMinutes = progress / (double) STEPS_PER_MINUTE - RANGE_MINUTES;
          // Snap to now near the middle, so it's easy to get back to the present.
          if (Math.abs(mOffsetMinutes) < 4)
            mOffsetMinutes = 0;
          updateLabel();
          mHost.invalidate();
        }

        @Override
        public void onStartTrackingTouch(SeekBar seekBar)
        {
          setPlaying(false);
        }

        @Override
        public void onStopTrackingTouch(SeekBar seekBar)
        {
          if (mOffsetMinutes == 0)
            seekBar.setProgress(RANGE_MINUTES * STEPS_PER_MINUTE);
        }
      });
      mPlayButton.setOnClickListener(v -> setPlaying(!mPlaying));
    }
    if (show)
    {
      placeTimeBar();
      // The map buttons may not be laid out yet; place it again once they are.
      mTimeBar.post(this::placeTimeBar);
      syncSeek();
      setPlaying(false);
      updateLabel();
    }
    mTimeBar.setVisibility(show ? View.VISIBLE : View.GONE);
  }

  /** Puts the time bar below the top-left map buttons (the layers button), so they stay tappable. */
  private void placeTimeBar()
  {
    if (mTimeBar == null)
      return;
    final int gap = (int) (8 * mHost.getResources().getDisplayMetrics().density);
    int top = mHost.getTopInset() + gap;
    final View parent = (View) mTimeBar.getParent();
    final View layers = mHost.getRootView().findViewById(R.id.layers_button);
    if (parent != null && layers != null && layers.isShown() && layers.getHeight() > 0)
    {
      final int[] p = new int[2];
      final int[] b = new int[2];
      parent.getLocationInWindow(p);
      layers.getLocationInWindow(b);
      top = Math.max(top, b[1] - p[1] + layers.getHeight() + gap);
    }
    final ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) mTimeBar.getLayoutParams();
    if (lp.topMargin != top)
    {
      lp.topMargin = top;
      mTimeBar.setLayoutParams(lp);
    }
  }

  private void setPlaying(boolean playing)
  {
    mPlaying = playing;
    mLastPlayTickMs = SystemClock.uptimeMillis();
    if (mPlayButton != null)
    {
      mPlayButton.setImageResource(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play);
      mPlayButton.setContentDescription(
          mHost.getContext().getString(playing ? R.string.live_radar_pause : R.string.live_radar_play));
    }
    if (playing)
    {
      if (mOffsetMinutes >= RANGE_MINUTES - 1)
        mOffsetMinutes = -RANGE_MINUTES;
      mHost.postInvalidateOnAnimation();
    }
  }

  private void syncSeek()
  {
    if (mSeek != null)
      mSeek.setProgress((int) Math.round((mOffsetMinutes + RANGE_MINUTES) * STEPS_PER_MINUTE));
  }

  private void updateLabel()
  {
    if (mLabel == null)
      return;
    final long time = selectedTime();
    final String clock = mTimeFormat.format(new Date(time * 1000));
    final int minutes = (int) Math.round(mOffsetMinutes);
    final String text;
    if (minutes == 0)
      text = mHost.getContext().getString(R.string.live_radar_now_label, clock);
    else if (minutes < 0)
      text = mHost.getContext().getString(R.string.live_radar_past_label, -minutes, clock);
    else
      text = mHost.getContext().getString(R.string.live_radar_forecast_label, minutes, clock);
    mLabel.setText(text);
  }

  private long selectedTime()
  {
    return System.currentTimeMillis() / 1000 + Math.round(mOffsetMinutes * 60);
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Data

  private void loadIndex(long generation)
  {
    try
    {
      final JSONObject root = new JSONObject(new String(Http.get(INDEX_URL), StandardCharsets.UTF_8));
      final String host = root.getString("host");
      final JSONObject radar = root.getJSONObject("radar");
      final List<Frame> frames = new ArrayList<>();
      addFrames(radar.optJSONArray("past"), frames);
      mHost.post(() -> {
        if (generation != mGeneration || frames.isEmpty())
          return;
        mTileHost = host;
        mFrames = frames;
        mFailed.clear();
        requestTiles();
        mHost.invalidate();
      });
    }
    catch (Exception e)
    {
      Logger.w(TAG, "Radar index failed", e);
    }
  }

  private static void addFrames(@Nullable JSONArray array, @NonNull List<Frame> out) throws Exception
  {
    if (array == null)
      return;
    for (int i = 0; i < array.length(); ++i)
    {
      final JSONObject f = array.getJSONObject(i);
      out.add(new Frame(f.getLong("time"), f.getString("path")));
    }
  }

  @Override
  void onViewportChanged(@NonNull MapViewport viewport)
  {
    final int w = mHost.getWidth();
    final int h = mHost.getHeight();
    if (w == 0 || h == 0)
      return;
    // Pick a tile zoom where a tile covers roughly 400 screen pixels or more.
    final double pixelsPerWorld = viewport.pixelsPerUnit() * 360;
    final int z =
        (int) Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, Math.floor(Math.log(pixelsPerWorld / 400) / Math.log(2))));
    final int n = 1 << z;
    double minX = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
    final double[][] corners = {{0, 0}, {w, 0}, {0, h}, {w, h}};
    for (double[] c : corners)
    {
      final double mx = viewport.toMercatorX(c[0], c[1]);
      final double my = viewport.toMercatorY(c[0], c[1]);
      minX = Math.min(minX, mx);
      maxX = Math.max(maxX, mx);
      minY = Math.min(minY, my);
      maxY = Math.max(maxY, my);
    }
    final int x0 = clamp((int) Math.floor((minX + 180) / 360 * n), n);
    final int x1 = clamp((int) Math.floor((maxX + 180) / 360 * n), n);
    // Tile rows count down from the top (mercator y = 180).
    final int y0 = clamp((int) Math.floor((180 - maxY) / 360 * n), n);
    final int y1 = clamp((int) Math.floor((180 - minY) / 360 * n), n);
    final List<TileKey> visible = new ArrayList<>();
    for (int ty = y0; ty <= y1; ++ty)
      for (int tx = x0; tx <= x1; ++tx)
        if (visible.size() < MAX_VISIBLE_TILES)
          visible.add(new TileKey(z, tx, ty));
    mVisible = visible;
    requestTiles();
  }

  private static int clamp(int v, int n)
  {
    return Math.max(0, Math.min(n - 1, v));
  }

  @NonNull
  private String tileUrl(@NonNull Frame f, @NonNull TileKey t)
  {
    return mTileHost + f.path + "/" + TILE_SIZE + "/" + t.z + "/" + t.x + "/" + t.y + TILE_SUFFIX;
  }

  /** Requests missing tiles for every frame, the frame nearest the selected time first. */
  private void requestTiles()
  {
    if (!isActive() || mFrames.isEmpty() || mTileExecutor == null)
      return;
    final long generation = mGeneration;
    final List<Frame> order = new ArrayList<>(mFrames);
    final long target = Math.min(selectedTime(), mFrames.get(mFrames.size() - 1).time);
    Collections.sort(order, (a, b) -> Long.compare(Math.abs(a.time - target), Math.abs(b.time - target)));
    for (Frame f : order)
    {
      for (TileKey t : mVisible)
      {
        final String url = tileUrl(f, t);
        if (mTiles.get(url) != null || mPending.contains(url) || mFailed.contains(url))
          continue;
        mPending.add(url);
        mTileExecutor.execute(() -> loadTile(url, generation));
      }
    }
  }

  private void loadTile(@NonNull String url, long generation)
  {
    RadarColors.Result result = null;
    try
    {
      final byte[] data = Http.get(url);
      final Bitmap raw = BitmapFactory.decodeByteArray(data, 0, data.length);
      if (raw != null)
        result = RadarColors.recolor(raw);
    }
    catch (Exception e)
    {
      Logger.w(TAG, "Radar tile failed: " + url, e);
    }
    final RadarColors.Result r = result;
    mHost.post(() -> {
      if (generation != mGeneration)
        return;
      mPending.remove(url);
      if (r == null)
        mFailed.add(url);
      else
      {
        mTiles.put(url, r.bitmap);
        mIntensity.put(url, r.intensity);
        maybeComputeFlow();
        mHost.invalidate();
      }
    });
  }

  /** Estimates the motion field once the newest frame and one about 30 minutes older are loaded. */
  private void maybeComputeFlow()
  {
    if (mFlowRunning || mFrames.size() < 2 || mVisible.isEmpty())
      return;
    final Frame newest = mFrames.get(mFrames.size() - 1);
    Frame older = mFrames.get(0);
    for (Frame f : mFrames)
      if (newest.time - f.time >= FLOW_SPAN_SECONDS)
        older = f;
    final StringBuilder inputs = new StringBuilder(newest.path).append('|').append(older.path);
    final List<int[]> keys = new ArrayList<>();
    final List<byte[]> a = new ArrayList<>();
    final List<byte[]> b = new ArrayList<>();
    for (TileKey t : mVisible)
    {
      final byte[] ia = mIntensity.get(tileUrl(older, t));
      final byte[] ib = mIntensity.get(tileUrl(newest, t));
      if (ia == null || ib == null)
        return; // Wait until every visible tile of both frames is in.
      keys.add(new int[] {t.z, t.x, t.y});
      a.add(ia);
      b.add(ib);
      inputs.append('|').append(t.id());
    }
    final String id = inputs.toString();
    if (id.equals(mFlowInputs))
      return;
    mFlowInputs = id;
    mFlowRunning = true;
    final long generation = mGeneration;
    final double dt = Math.max(60, newest.time - older.time);
    mHost.executor().execute(() -> {
      final RadarFlow flow = RadarFlow.compute(keys, a, b, dt);
      mHost.post(() -> {
        mFlowRunning = false;
        if (generation != mGeneration)
          return;
        mFlow = flow;
        mMeshFlow.clear();
        mHost.invalidate();
      });
    });
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Drawing

  @Override
  void draw(@NonNull Canvas canvas, @NonNull MapViewport viewport)
  {
    if (mPlaying)
    {
      final long now = SystemClock.uptimeMillis();
      mOffsetMinutes += (now - mLastPlayTickMs) / 1000.0 * PLAY_MINUTES_PER_SECOND;
      mLastPlayTickMs = now;
      if (mOffsetMinutes > RANGE_MINUTES)
        mOffsetMinutes = -RANGE_MINUTES;
      syncSeek();
      updateLabel();
      mHost.postInvalidateOnAnimation();
    }
    if (mFrames.isEmpty() || mVisible.isEmpty())
      return;

    final long t = selectedTime();
    final Frame first = mFrames.get(0);
    final Frame last = mFrames.get(mFrames.size() - 1);
    Frame a = null;
    Frame b = null;
    if (t >= last.time)
      a = last;
    else if (t <= first.time)
      a = first;
    else
    {
      for (int i = 0; i + 1 < mFrames.size(); ++i)
      {
        if (mFrames.get(i).time <= t && t < mFrames.get(i + 1).time)
        {
          a = mFrames.get(i);
          b = mFrames.get(i + 1);
          break;
        }
      }
      if (a == null)
        a = last;
    }

    // Forecasts fade as they get further out, as a reminder they're estimates.
    final double lead = Math.max(0, t - last.time) / 60.0;
    final int alpha = (int) Math.round(OPACITY * (1 - 0.45 * Math.min(1, lead / RANGE_MINUTES)));
    mLayerPaint.setAlpha(alpha);
    canvas.saveLayer(0, 0, canvas.getWidth(), canvas.getHeight(), mLayerPaint);
    if (b == null)
    {
      mPaintA.setAlpha(255);
      for (TileKey key : mVisible)
        drawTile(canvas, viewport, a, key, t - a.time, mPaintA);
    }
    else
    {
      final float f = (float) (t - a.time) / (b.time - a.time);
      for (TileKey key : mVisible)
      {
        final boolean hasA = mTiles.get(tileUrl(a, key)) != null;
        final boolean hasB = mTiles.get(tileUrl(b, key)) != null;
        // Linear blend: A * (1 - f) + B * f, with B added on top. A missing frame falls back to the other.
        mPaintA.setAlpha(hasB ? Math.round(255 * (1 - f)) : 255);
        mPaintB.setAlpha(hasA ? Math.round(255 * f) : 255);
        if (hasA)
          drawTile(canvas, viewport, a, key, t - a.time, mPaintA);
        if (hasB)
          drawTile(canvas, viewport, b, key, t - b.time, mPaintB);
      }
    }
    canvas.restore();
  }

  /** Draws one tile of a frame, moved along the motion field by dtSeconds. */
  private void drawTile(@NonNull Canvas canvas, @NonNull MapViewport viewport, @NonNull Frame frame,
                        @NonNull TileKey key, long dtSeconds, @NonNull Paint paint)
  {
    final Bitmap bmp = mTiles.get(tileUrl(frame, key));
    if (bmp == null)
      return;
    final int n = 1 << key.z;
    final double span = 360.0 / n;
    final double left = key.x * span - 180;
    final double top = 180 - key.y * span;
    final float[] flow = meshFlow(key, left, top, span);
    int k = 0;
    for (int j = 0; j <= MESH; ++j)
    {
      for (int i = 0; i <= MESH; ++i)
      {
        final int v = j * (MESH + 1) + i;
        final double mx = left + span * i / MESH + flow[2 * v] * dtSeconds;
        final double my = top - span * j / MESH + flow[2 * v + 1] * dtSeconds;
        mVerts[k++] = (float) viewport.toPixelX(mx, my);
        mVerts[k++] = (float) viewport.toPixelY(mx, my);
      }
    }
    // drawBitmapMesh spreads the bitmap evenly over the vertex grid, so screen positions are all it needs.
    canvas.drawBitmapMesh(bmp, MESH, MESH, mVerts, 0, null, 0, paint);
  }

  /** Motion (mercator units per second) at each mesh vertex of a tile, cached per motion field. */
  @NonNull
  private float[] meshFlow(@NonNull TileKey key, double left, double top, double span)
  {
    final String id = key.id();
    float[] flow = mMeshFlow.get(id);
    if (flow != null)
      return flow;
    flow = new float[(MESH + 1) * (MESH + 1) * 2];
    if (!mFlow.isEmpty())
    {
      for (int j = 0; j <= MESH; ++j)
      {
        for (int i = 0; i <= MESH; ++i)
        {
          final int v = j * (MESH + 1) + i;
          mFlow.velocityAt(left + span * i / MESH, top - span * j / MESH, mTmp);
          flow[2 * v] = (float) mTmp[0];
          flow[2 * v + 1] = (float) mTmp[1];
        }
      }
    }
    mMeshFlow.put(id, flow);
    return flow;
  }
}
