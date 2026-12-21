package app.organicmaps.live;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.widget.NestedScrollView;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.R;
import com.google.android.material.bottomsheet.BottomSheetBehavior;
import java.util.ArrayList;
import java.util.List;

/** The bottom drawer that shows details of a tapped train, tram or plane. */
final class LiveInfoSheet
{
  interface Listener
  {
    void onSheetClosed();
  }

  static final class StopRow
  {
    String name = "";
    String detail = "";
    String time = "";
    String delay = "";
    int delayColor;
    boolean past;
    boolean current;
    /** See {@link StopTimelineView#bind}. */
    float vehicleProgress = -1;
  }

  static final class DetailRow
  {
    final String label;
    final String value;

    DetailRow(String label, String value)
    {
      this.label = label;
      this.value = value;
    }
  }

  private final View mRoot;
  private final BottomSheetBehavior<View> mBehavior;
  private final TextView mBadge;
  private final TextView mTitle;
  private final TextView mSubtitle;
  private final NestedScrollView mPlaneScroll;
  private final ImageView mPhoto;
  private final TextView mPhotoCredit;
  private final LinearLayout mRows;
  private final RecyclerView mStops;
  private final StopsAdapter mAdapter = new StopsAdapter();
  @Nullable
  private Listener mListener;
  /** Row the list was last scrolled to, so it follows the vehicle until the user scrolls it themselves. */
  private int mScrolledIndex = -1;
  private boolean mUserScrolled;

  @Nullable
  static LiveInfoSheet find(@NonNull View anyView)
  {
    final View root = anyView.getRootView().findViewById(R.id.live_info_sheet);
    return root == null ? null : new LiveInfoSheet(root);
  }

  private LiveInfoSheet(@NonNull View root)
  {
    mRoot = root;
    mBehavior = BottomSheetBehavior.from(root);
    mBadge = root.findViewById(R.id.live_info_badge);
    mTitle = root.findViewById(R.id.live_info_title);
    mSubtitle = root.findViewById(R.id.live_info_subtitle);
    mPlaneScroll = root.findViewById(R.id.live_info_plane);
    mPhoto = root.findViewById(R.id.live_info_photo);
    mPhotoCredit = root.findViewById(R.id.live_info_photo_credit);
    mRows = root.findViewById(R.id.live_info_rows);
    mStops = root.findViewById(R.id.live_info_stops);
    mStops.setLayoutManager(new LinearLayoutManager(root.getContext()));
    mStops.setAdapter(mAdapter);
    mStops.addOnScrollListener(new RecyclerView.OnScrollListener() {
      @Override
      public void onScrollStateChanged(@NonNull RecyclerView view, int state)
      {
        if (state == RecyclerView.SCROLL_STATE_DRAGGING)
          mUserScrolled = true;
      }
    });
    root.findViewById(R.id.live_info_close).setOnClickListener(v -> hide());
    mBehavior.setHideable(true);
    mBehavior.setState(BottomSheetBehavior.STATE_HIDDEN);
    mBehavior.addBottomSheetCallback(new BottomSheetBehavior.BottomSheetCallback() {
      @Override
      public void onStateChanged(@NonNull View sheet, int state)
      {
        if (state == BottomSheetBehavior.STATE_HIDDEN)
          sheet.setVisibility(View.GONE);
        if (state == BottomSheetBehavior.STATE_HIDDEN && mListener != null)
        {
          final Listener l = mListener;
          mListener = null;
          l.onSheetClosed();
        }
      }

      @Override
      public void onSlide(@NonNull View sheet, float offset) {}
    });
  }

  boolean isShowing()
  {
    return mBehavior.getState() != BottomSheetBehavior.STATE_HIDDEN;
  }

  /** Opens the drawer for a new item; the previous item's listener is told it closed. */
  void open(@NonNull Listener listener, boolean stops)
  {
    if (mListener != null && mListener != listener)
      mListener.onSheetClosed();
    mListener = listener;
    mScrolledIndex = -1;
    mUserScrolled = false;
    mPlaneScroll.setVisibility(stops ? View.GONE : View.VISIBLE);
    mStops.setVisibility(stops ? View.VISIBLE : View.GONE);
    mPhoto.setVisibility(View.GONE);
    mPhotoCredit.setVisibility(View.GONE);
    mRows.removeAllViews();
    mAdapter.setRows(new ArrayList<>());
    mRoot.setVisibility(View.VISIBLE);
    if (mBehavior.getState() == BottomSheetBehavior.STATE_HIDDEN)
      mBehavior.setState(BottomSheetBehavior.STATE_HALF_EXPANDED);
  }

  /** Closes the drawer, telling the current listener. */
  void hide()
  {
    mBehavior.setState(BottomSheetBehavior.STATE_HIDDEN);
  }

  boolean isOwnedBy(@NonNull Listener listener)
  {
    return mListener == listener;
  }

  void setHeader(@NonNull String badge, int badgeColor, @NonNull String title, @NonNull String subtitle)
  {
    mBadge.setText(badge);
    mBadge.setVisibility(badge.isEmpty() ? View.GONE : View.VISIBLE);
    final GradientDrawable bg = (GradientDrawable) mBadge.getBackground().mutate();
    bg.setColor(badgeColor);
    mTitle.setText(title);
    mSubtitle.setText(subtitle);
    mSubtitle.setVisibility(subtitle.isEmpty() ? View.GONE : View.VISIBLE);
  }

  void setStops(@NonNull List<StopRow> rows, int color)
  {
    mAdapter.mColor = color;
    mAdapter.setRows(rows);
    if (!mUserScrolled)
    {
      for (int i = 0; i < rows.size(); ++i)
      {
        if (rows.get(i).current)
        {
          if (i != mScrolledIndex)
          {
            ((LinearLayoutManager) mStops.getLayoutManager()).scrollToPositionWithOffset(Math.max(0, i - 1), 0);
            mScrolledIndex = i;
          }
          break;
        }
      }
    }
  }

  void setDetails(@NonNull List<DetailRow> rows)
  {
    final LayoutInflater inflater = LayoutInflater.from(mRoot.getContext());
    // Reuse row views so text selection isn't lost on every refresh.
    while (mRows.getChildCount() > rows.size())
      mRows.removeViewAt(mRows.getChildCount() - 1);
    for (int i = 0; i < rows.size(); ++i)
    {
      View row = i < mRows.getChildCount() ? mRows.getChildAt(i) : null;
      if (row == null)
      {
        row = inflater.inflate(R.layout.item_live_detail, mRows, false);
        mRows.addView(row);
      }
      ((TextView) row.findViewById(R.id.live_detail_label)).setText(rows.get(i).label);
      ((TextView) row.findViewById(R.id.live_detail_value)).setText(rows.get(i).value);
    }
  }

  void setPhoto(@Nullable Bitmap photo, @NonNull String credit)
  {
    mPhoto.setImageBitmap(photo);
    mPhoto.setVisibility(photo == null ? View.GONE : View.VISIBLE);
    mPhotoCredit.setText(credit);
    mPhotoCredit.setVisibility(photo == null || credit.isEmpty() ? View.GONE : View.VISIBLE);
  }

  private static final class StopHolder extends RecyclerView.ViewHolder
  {
    final StopTimelineView timeline;
    final TextView name;
    final TextView detail;
    final TextView time;
    final TextView delay;

    StopHolder(@NonNull View v)
    {
      super(v);
      timeline = v.findViewById(R.id.live_stop_timeline);
      name = v.findViewById(R.id.live_stop_name);
      detail = v.findViewById(R.id.live_stop_detail);
      time = v.findViewById(R.id.live_stop_time);
      delay = v.findViewById(R.id.live_stop_delay);
    }
  }

  private static final class StopsAdapter extends RecyclerView.Adapter<StopHolder>
  {
    @NonNull
    private List<StopRow> mRows = new ArrayList<>();
    int mColor = Color.GRAY;

    @SuppressWarnings("NotifyDataSetChanged")
    void setRows(@NonNull List<StopRow> rows)
    {
      mRows = rows;
      notifyDataSetChanged();
    }

    @NonNull
    @Override
    public StopHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType)
    {
      return new StopHolder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_live_stop, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull StopHolder h, int position)
    {
      final StopRow r = mRows.get(position);
      h.timeline.bind(mColor, position == 0, position == mRows.size() - 1, r.past, r.vehicleProgress);
      h.name.setText(r.name);
      h.name.setTypeface(null, r.current ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
      h.detail.setText(r.detail);
      h.detail.setVisibility(r.detail.isEmpty() ? View.GONE : View.VISIBLE);
      h.time.setText(r.time);
      h.delay.setText(r.delay);
      h.delay.setTextColor(r.delayColor);
      h.delay.setVisibility(r.delay.isEmpty() ? View.GONE : View.VISIBLE);
      final float alpha = r.past ? 0.45f : 1f;
      h.name.setAlpha(alpha);
      h.detail.setAlpha(alpha);
      h.time.setAlpha(alpha);
      h.delay.setAlpha(alpha);
    }

    @Override
    public int getItemCount()
    {
      return mRows.size();
    }
  }
}
