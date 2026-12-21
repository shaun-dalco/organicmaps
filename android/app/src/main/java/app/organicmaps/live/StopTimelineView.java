package app.organicmaps.live;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import androidx.annotation.Nullable;

/** The route line and stop dot drawn at the left of each stop row, with the vehicle marker on the current leg. */
public class StopTimelineView extends View
{
  private final Paint mLine = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mDot = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mDotStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint mVehicle = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final float mDensity;
  private int mColor = Color.GRAY;
  private boolean mFirst;
  private boolean mLast;
  private boolean mPast;
  /** -1: no vehicle on this row; 0: at the stop; 0..1: between this stop and the next (drawn below the dot). */
  private float mVehicleProgress = -1;

  public StopTimelineView(Context context, @Nullable AttributeSet attrs)
  {
    super(context, attrs);
    mDensity = getResources().getDisplayMetrics().density;
    mLine.setStrokeWidth(4 * mDensity);
    mLine.setStrokeCap(Paint.Cap.BUTT);
    mDot.setColor(Color.WHITE);
    mDotStroke.setStyle(Paint.Style.STROKE);
    mDotStroke.setStrokeWidth(3 * mDensity);
    mVehicle.setStyle(Paint.Style.FILL);
  }

  void bind(int color, boolean first, boolean last, boolean past, float vehicleProgress)
  {
    mColor = color;
    mFirst = first;
    mLast = last;
    mPast = past;
    mVehicleProgress = vehicleProgress;
    invalidate();
  }

  @Override
  protected void onDraw(Canvas canvas)
  {
    final float cx = getWidth() / 2f;
    final float cy = getHeight() / 2f;
    final int faded = Color.argb(90, Color.red(mColor), Color.green(mColor), Color.blue(mColor));
    // Top half: the leg arriving at this stop; bottom half: the leg leaving it.
    if (!mFirst)
    {
      mLine.setColor(mPast || mVehicleProgress == 0 ? faded : mColor);
      canvas.drawLine(cx, 0, cx, cy, mLine);
    }
    if (!mLast)
    {
      mLine.setColor(mPast && mVehicleProgress < 0 ? faded : mColor);
      canvas.drawLine(cx, cy, cx, getHeight(), mLine);
    }
    mDotStroke.setColor(mPast ? faded : mColor);
    final float r = (mFirst || mLast ? 6 : 5) * mDensity;
    canvas.drawCircle(cx, cy, r, mDot);
    canvas.drawCircle(cx, cy, r, mDotStroke);
    if (mVehicleProgress >= 0)
    {
      final float vy = cy + mVehicleProgress * (getHeight() - cy);
      mVehicle.setColor(Color.WHITE);
      canvas.drawCircle(cx, vy, 9 * mDensity, mVehicle);
      mVehicle.setColor(mColor);
      canvas.drawCircle(cx, vy, 7 * mDensity, mVehicle);
    }
  }
}
