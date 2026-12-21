package app.organicmaps.live;

import android.content.Context;
import android.graphics.Canvas;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import app.organicmaps.sdk.overlay.LiveLayers;
import app.organicmaps.sdk.overlay.MapViewport;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Transparent view above the map that draws the live layers (rain radar, trains and trams, planes) using the map's
 * current projection. Touches pass through to the map unless they start on a vehicle or plane.
 */
public class LiveOverlayView extends View implements MapViewport.Listener, LiveLayers.Listener
{
  /** The core keeps a single viewport listener; only the view that set it may clear it. */
  @Nullable
  private static LiveOverlayView sViewportOwner;

  private final RadarLayer mRadar;
  private final TransitLayer mTransit;
  private final PlaneLayer mPlanes;
  private final LiveLayer[] mLayers;
  private final HeadingCone mCone;
  @Nullable
  private MapViewport mViewport;
  @Nullable
  private ScheduledExecutorService mExecutor;
  private boolean mAttached;
  private int mTopInset;
  @Nullable
  private Runnable mPendingTap;
  @Nullable
  private LiveInfoSheet mInfoSheet;
  private float mDownX;
  private float mDownY;
  private final int mTouchSlop;

  public LiveOverlayView(Context context)
  {
    this(context, null);
  }

  public LiveOverlayView(Context context, @Nullable AttributeSet attrs)
  {
    super(context, attrs);
    mRadar = new RadarLayer(this);
    mTransit = new TransitLayer(this);
    mPlanes = new PlaneLayer(this);
    // Drawing order: radar under vehicles, planes on top.
    mLayers = new LiveLayer[] {mRadar, mTransit, mPlanes};
    mCone = new HeadingCone(this);
    mTouchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    setWillNotDraw(false);
    ViewCompat.setOnApplyWindowInsetsListener(this, (v, insets) -> {
      final Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
      mTopInset = bars.top;
      return insets;
    });
  }

  @NonNull
  ScheduledExecutorService executor()
  {
    if (mExecutor == null)
      mExecutor = Executors.newScheduledThreadPool(2);
    return mExecutor;
  }

  int getTopInset()
  {
    return mTopInset;
  }

  /** The shared details drawer, or null if the screen has none. */
  @Nullable
  LiveInfoSheet infoSheet()
  {
    if (mInfoSheet == null)
      mInfoSheet = LiveInfoSheet.find(this);
    return mInfoSheet;
  }

  @Override
  protected void onAttachedToWindow()
  {
    super.onAttachedToWindow();
    mAttached = true;
    LiveLayers.addListener(this);
    MapViewport.nativeSetListener(this);
    sViewportOwner = this;
    mViewport = MapViewport.current();
    ViewCompat.requestApplyInsets(this);
    updateLayers();
  }

  @Override
  protected void onDetachedFromWindow()
  {
    mAttached = false;
    LiveLayers.removeListener(this);
    if (sViewportOwner == this)
    {
      MapViewport.nativeSetListener(null);
      sViewportOwner = null;
    }
    updateLayers();
    if (mExecutor != null)
      mExecutor.shutdownNow();
    mExecutor = null;
    super.onDetachedFromWindow();
  }

  @Override
  protected void onWindowVisibilityChanged(int visibility)
  {
    super.onWindowVisibilityChanged(visibility);
    updateLayers();
  }

  @Override
  protected void onSizeChanged(int w, int h, int oldw, int oldh)
  {
    super.onSizeChanged(w, h, oldw, oldh);
    if (mViewport != null)
      for (LiveLayer layer : mLayers)
        layer.onViewportChanged(mViewport);
  }

  @Override
  public void onLiveLayersChanged()
  {
    updateLayers();
  }

  private void updateLayers()
  {
    final Context context = getContext();
    final boolean running = mAttached && getWindowVisibility() == VISIBLE;
    mCone.setListening(running);
    // Layers need a viewport before they start so their first request covers the visible area.
    if (running && mViewport != null)
      for (LiveLayer layer : mLayers)
        layer.onViewportChanged(mViewport);
    mRadar.setActive(running && LiveLayers.isEnabled(context, LiveLayers.Layer.RAIN_RADAR));
    // Without a Transport Victoria key only the keyless regions (Queensland) are shown.
    mTransit.setActive(running && LiveLayers.isEnabled(context, LiveLayers.Layer.TRANSIT));
    mPlanes.setActive(running && LiveLayers.isEnabled(context, LiveLayers.Layer.PLANES));
    invalidate();
  }

  @Override
  public void onViewportChanged(@NonNull double[] values)
  {
    final MapViewport viewport = MapViewport.fromNative(values);
    mViewport = viewport;
    for (LiveLayer layer : mLayers)
      if (layer.isActive())
        layer.onViewportChanged(viewport);
    invalidate();
  }

  @Override
  protected void onDraw(@NonNull Canvas canvas)
  {
    super.onDraw(canvas);
    final MapViewport viewport = mViewport;
    // The overlay uses a flat projection, so it can't line up with the tilted 3D view.
    if (viewport == null || viewport.isPerspective)
      return;
    mCone.draw(canvas, viewport);
    for (LiveLayer layer : mLayers)
      if (layer.isActive())
        layer.draw(canvas, viewport);
  }

  @Override
  public boolean onTouchEvent(MotionEvent event)
  {
    switch (event.getActionMasked())
    {
    case MotionEvent.ACTION_DOWN ->
    {
      mPendingTap = tapAction(event.getX(), event.getY());
      mDownX = event.getX();
      mDownY = event.getY();
      // Returning false lets the map handle the whole gesture.
      return mPendingTap != null;
    }
    case MotionEvent.ACTION_MOVE ->
    {
      if (Math.hypot(event.getX() - mDownX, event.getY() - mDownY) > mTouchSlop)
        mPendingTap = null;
      return true;
    }
    case MotionEvent.ACTION_UP ->
    {
      if (mPendingTap != null)
      {
        final Runnable tap = mPendingTap;
        mPendingTap = null;
        performClick();
        tap.run();
      }
      return true;
    }
    case MotionEvent.ACTION_CANCEL ->
    {
      mPendingTap = null;
      return true;
    }
    default ->
    {
      return mPendingTap != null;
    }
    }
  }

  @Override
  public boolean performClick()
  {
    return super.performClick();
  }

  @Nullable
  private Runnable tapAction(float x, float y)
  {
    final MapViewport viewport = mViewport;
    if (viewport == null || viewport.isPerspective)
      return null;
    // Topmost layer first.
    for (int i = mLayers.length - 1; i >= 0; --i)
    {
      if (!mLayers[i].isActive())
        continue;
      final Runnable action = mLayers[i].tapAction(viewport, x, y);
      if (action != null)
        return action;
    }
    return null;
  }
}
