package app.organicmaps.live;

import android.graphics.Canvas;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import app.organicmaps.sdk.overlay.MapViewport;

/** One live layer drawn by {@link LiveOverlayView}. All methods run on the main thread. */
abstract class LiveLayer
{
  @NonNull
  protected final LiveOverlayView mHost;
  private boolean mActive;

  LiveLayer(@NonNull LiveOverlayView host)
  {
    mHost = host;
  }

  @MainThread
  final void setActive(boolean active)
  {
    if (mActive == active)
      return;
    mActive = active;
    if (active)
      onStart();
    else
      onStop();
    mHost.invalidate();
  }

  final boolean isActive()
  {
    return mActive;
  }

  protected abstract void onStart();

  protected abstract void onStop();

  abstract void draw(@NonNull Canvas canvas, @NonNull MapViewport viewport);

  void onViewportChanged(@NonNull MapViewport viewport) {}

  /** Returns a description of the item under the given pixel, or null if there is none. */
  @Nullable
  String hitTest(@NonNull MapViewport viewport, float x, float y)
  {
    return null;
  }
}
