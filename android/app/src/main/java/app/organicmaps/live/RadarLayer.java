package app.organicmaps.live;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.LruCache;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.R;
import app.organicmaps.sdk.overlay.MapViewport;
import app.organicmaps.sdk.util.log.Logger;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Animated rain radar loop from RainViewer, whose Australian coverage comes from the Bureau of Meteorology radar
 * network. Tiles stop at zoom 7, so closer views show scaled-up zoom 7 tiles.
 */
final class RadarLayer extends LiveLayer
{
  private static final String TAG = RadarLayer.class.getSimpleName();
  private static final String INDEX_URL = "https://api.rainviewer.com/public/weather-maps.json";
  private static final int TILE_SIZE = 256;
  private static final int MAX_ZOOM = 7;
  private static final int MIN_ZOOM = 2;
  private static final int MAX_VISIBLE_TILES = 36;
  /** RainViewer "Universal Blue" palette, smoothed, with snow shown. */
  private static final String TILE_SUFFIX = "/2/1_1.png";
  private static final long INDEX_REFRESH_SECONDS = 5 * 60;
  private static final long FRAME_MS = 500;
  private static final long LAST_FRAME_HOLD_MS = 2000;
  private static final int OPACITY = 170;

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
  }

  private final LruCache<String, Bitmap> mTiles = new LruCache<>(48 * 1024 * 1024) {
    @Override
    protected int sizeOf(String key, Bitmap value)
    {
      return value.getByteCount();
    }
  };
  private final Set<String> mPending = new HashSet<>();
  private final Set<String> mFailed = new HashSet<>();
  @NonNull
  private List<Frame> mFrames = new ArrayList<>();
  private String mTileHost = "";
  @NonNull
  private List<TileKey> mVisible = new ArrayList<>();
  private int mFrameIndex;
  private long mFrameStartedMs;
  @Nullable
  private ScheduledFuture<?> mIndexPoll;
  private long mGeneration;
  @Nullable
  private ExecutorService mTileExecutor;
  private final Paint mTilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Paint mBadge = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mBadgeText = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Matrix mMatrix = new Matrix();
  private final float[] mSrc = {0, 0, TILE_SIZE, 0, 0, TILE_SIZE};
  private final float[] mDst = new float[6];
  private final RectF mBadgeRect = new RectF();
  private final float mDensity;
  private final DateFormat mTimeFormat;

  private final Runnable mAnimate = new Runnable() {
    @Override
    public void run()
    {
      if (!isActive())
        return;
      advanceFrame();
      mHost.invalidate();
      mHost.postDelayed(this, FRAME_MS);
    }
  };

  RadarLayer(@NonNull LiveOverlayView host)
  {
    super(host);
    mDensity = host.getResources().getDisplayMetrics().density;
    mTimeFormat = android.text.format.DateFormat.getTimeFormat(host.getContext());
    mTilePaint.setAlpha(OPACITY);
    mBadge.setColor(Color.argb(200, 0x20, 0x20, 0x20));
    mBadgeText.setColor(Color.WHITE);
    mBadgeText.setTextSize(12 * mDensity);
    mBadgeText.setTextAlign(Paint.Align.CENTER);
  }

  @Override
  protected void onStart()
  {
    final long generation = ++mGeneration;
    mTileExecutor = Executors.newFixedThreadPool(4);
    mIndexPoll = mHost.executor().scheduleWithFixedDelay(() -> loadIndex(generation), 0, INDEX_REFRESH_SECONDS,
                                                         TimeUnit.SECONDS);
    mFrameStartedMs = SystemClock.uptimeMillis();
    mHost.postDelayed(mAnimate, FRAME_MS);
  }

  @Override
  protected void onStop()
  {
    ++mGeneration;
    if (mIndexPoll != null)
      mIndexPoll.cancel(false);
    mIndexPoll = null;
    mHost.removeCallbacks(mAnimate);
    if (mTileExecutor != null)
      mTileExecutor.shutdownNow();
    mTileExecutor = null;
    mPending.clear();
    mFailed.clear();
  }

  private void loadIndex(long generation)
  {
    try
    {
      final JSONObject root = new JSONObject(new String(Http.get(INDEX_URL), StandardCharsets.UTF_8));
      final String host = root.getString("host");
      final JSONObject radar = root.getJSONObject("radar");
      final List<Frame> frames = new ArrayList<>();
      addFrames(radar.optJSONArray("past"), frames);
      addFrames(radar.optJSONArray("nowcast"), frames);
      mHost.post(() -> {
        if (generation != mGeneration || frames.isEmpty())
          return;
        mTileHost = host;
        mFrames = frames;
        mFailed.clear();
        mFrameIndex = frames.size() - 1;
        mFrameStartedMs = SystemClock.uptimeMillis();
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
    // Pick a tile zoom where a tile covers roughly 512 screen pixels or more.
    final double pixelsPerWorld = viewport.pixelsPerUnit() * 360;
    final int z = (int) Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, Math.floor(Math.log(pixelsPerWorld / 512) / Math.log(2))));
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

  /** Requests missing tiles for every frame, newest first. */
  private void requestTiles()
  {
    if (!isActive() || mFrames.isEmpty() || mTileExecutor == null)
      return;
    final long generation = mGeneration;
    for (int i = mFrames.size() - 1; i >= 0; --i)
    {
      for (TileKey t : mVisible)
      {
        final String url = tileUrl(mFrames.get(i), t);
        if (mTiles.get(url) != null || mPending.contains(url) || mFailed.contains(url))
          continue;
        mPending.add(url);
        mTileExecutor.execute(() -> loadTile(url, generation));
      }
    }
  }

  private void loadTile(@NonNull String url, long generation)
  {
    Bitmap bitmap = null;
    try
    {
      final byte[] data = Http.get(url);
      bitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
    }
    catch (Exception e)
    {
      Logger.w(TAG, "Radar tile failed: " + url, e);
    }
    final Bitmap result = bitmap;
    mHost.post(() -> {
      if (generation != mGeneration)
        return;
      mPending.remove(url);
      if (result == null)
        mFailed.add(url);
      else
        mTiles.put(url, result);
    });
  }

  private boolean isFrameReady(int index)
  {
    final Frame f = mFrames.get(index);
    for (TileKey t : mVisible)
    {
      final String url = tileUrl(f, t);
      if (mTiles.get(url) == null && !mFailed.contains(url))
        return false;
    }
    return true;
  }

  private void advanceFrame()
  {
    if (mFrames.isEmpty())
      return;
    final long now = SystemClock.uptimeMillis();
    final boolean isLast = mFrameIndex == mFrames.size() - 1;
    if (now - mFrameStartedMs < (isLast ? LAST_FRAME_HOLD_MS : FRAME_MS))
      return;
    // Step to the next frame whose tiles are all loaded, wrapping around; stay put if none is.
    for (int step = 1; step <= mFrames.size(); ++step)
    {
      final int next = (mFrameIndex + step) % mFrames.size();
      if (isFrameReady(next))
      {
        mFrameIndex = next;
        mFrameStartedMs = now;
        return;
      }
    }
  }

  @Override
  void draw(@NonNull Canvas canvas, @NonNull MapViewport viewport)
  {
    if (mFrames.isEmpty())
      return;
    final Frame frame = mFrames.get(Math.min(mFrameIndex, mFrames.size() - 1));
    for (TileKey t : mVisible)
    {
      final Bitmap bmp = mTiles.get(tileUrl(frame, t));
      if (bmp == null)
        continue;
      final int n = 1 << t.z;
      final double left = t.x * 360.0 / n - 180;
      final double right = (t.x + 1) * 360.0 / n - 180;
      final double top = 180 - t.y * 360.0 / n;
      final double bottom = 180 - (t.y + 1) * 360.0 / n;
      mDst[0] = (float) viewport.toPixelX(left, top);
      mDst[1] = (float) viewport.toPixelY(left, top);
      mDst[2] = (float) viewport.toPixelX(right, top);
      mDst[3] = (float) viewport.toPixelY(right, top);
      mDst[4] = (float) viewport.toPixelX(left, bottom);
      mDst[5] = (float) viewport.toPixelY(left, bottom);
      mMatrix.setPolyToPoly(mSrc, 0, mDst, 0, 3);
      mMatrix.preScale(TILE_SIZE / (float) bmp.getWidth(), TILE_SIZE / (float) bmp.getHeight());
      canvas.drawBitmap(bmp, mMatrix, mTilePaint);
    }
    drawBadge(canvas, frame);
  }

  private void drawBadge(@NonNull Canvas canvas, @NonNull Frame frame)
  {
    final long minutesAgo = Math.max(0, (System.currentTimeMillis() / 1000 - frame.time) / 60);
    final String time = mTimeFormat.format(new Date(frame.time * 1000));
    final String text = mHost.getContext().getString(R.string.live_radar_time, time)
                      + (minutesAgo > 0 ? "  (" + minutesAgo + " min ago)" : "");
    final float cx = canvas.getWidth() / 2f;
    final float top = mHost.getTopInset() + 8 * mDensity;
    final float halfW = mBadgeText.measureText(text) / 2 + 10 * mDensity;
    final float height = 24 * mDensity;
    mBadgeRect.set(cx - halfW, top, cx + halfW, top + height);
    canvas.drawRoundRect(mBadgeRect, height / 2, height / 2, mBadge);
    canvas.drawText(text, cx, top + height / 2 - (mBadgeText.ascent() + mBadgeText.descent()) / 2, mBadgeText);
    // Progress dots: which frame of the loop is showing.
    final int count = mFrames.size();
    final float dotGap = 6 * mDensity;
    final float startX = cx - (count - 1) * dotGap / 2;
    final float dotY = top + height + 6 * mDensity;
    for (int i = 0; i < count; ++i)
    {
      mBadge.setAlpha(i == mFrameIndex ? 230 : 110);
      canvas.drawCircle(startX + i * dotGap, dotY, (i == mFrameIndex ? 2.5f : 1.8f) * mDensity, mBadge);
    }
    mBadge.setAlpha(200);
  }
}
