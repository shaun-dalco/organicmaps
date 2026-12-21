package app.organicmaps.maplayer;

import android.content.Context;
import android.os.Bundle;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import app.organicmaps.MwmApplication;
import app.organicmaps.R;
import app.organicmaps.live.TransportKeyDialog;
import app.organicmaps.sdk.maplayer.Mode;
import app.organicmaps.sdk.overlay.LiveLayers;
import app.organicmaps.sdk.util.SharedPropertiesUtils;
import app.organicmaps.util.ThemeSwitcher;
import app.organicmaps.util.Utils;
import app.organicmaps.util.bottomsheet.MenuBottomSheetFragment;
import com.google.android.material.button.MaterialButton;
import java.util.ArrayList;
import java.util.List;

public class ToggleMapLayerFragment extends Fragment
{
  private static final String LAYERS_MENU_ID = "LAYERS_MENU_BOTTOM_SHEET";
  @Nullable
  private LayersAdapter mAdapter;
  private MapButtonsController mMapButtonsController;

  @Nullable
  @Override
  public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                           @Nullable Bundle savedInstanceState)
  {
    View mRoot = inflater.inflate(R.layout.fragment_toggle_map_layer, container, false);

    mMapButtonsController =
        (MapButtonsController) requireActivity().getSupportFragmentManager().findFragmentById(R.id.map_buttons);
    MaterialButton mCloseButton = mRoot.findViewById(R.id.close_button);
    mCloseButton.setOnClickListener(view -> closeLayerBottomSheet());

    initRecycler(mRoot);
    return mRoot;
  }

  private void initRecycler(@NonNull View root)
  {
    RecyclerView recycler = root.findViewById(R.id.recycler);
    final List<LayerBottomSheetItem> items = getLayersItems();
    // With the live layers there are too many buttons for one row, so wrap them into two even rows.
    final int columns = items.size() > 6 ? (items.size() + 1) / 2 : items.size();
    RecyclerView.LayoutManager layoutManager = new GridLayoutManager(requireContext(), columns) {
      @Override
      public RecyclerView.LayoutParams generateDefaultLayoutParams()
      {
        return fillCell(super.generateDefaultLayoutParams());
      }

      @Override
      public RecyclerView.LayoutParams generateLayoutParams(Context c, AttributeSet attrs)
      {
        return fillCell(super.generateLayoutParams(c, attrs));
      }

      @Override
      public RecyclerView.LayoutParams generateLayoutParams(ViewGroup.LayoutParams lp)
      {
        return fillCell(super.generateLayoutParams(lp));
      }

      private RecyclerView.LayoutParams fillCell(RecyclerView.LayoutParams lp)
      {
        lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
        return lp;
      }

      @Override
      public boolean canScrollVertically()
      {
        return false;
      }
    };
    recycler.setLayoutManager(layoutManager);
    mAdapter = new LayersAdapter(items);
    recycler.setAdapter(mAdapter);
    recycler.setNestedScrollingEnabled(false);
  }

  private List<LayerBottomSheetItem> getLayersItems()
  {
    List<Mode> availableLayers = LayersUtils.getAvailableLayers();
    List<LayerBottomSheetItem> items = new ArrayList<>();
    for (Mode layer : availableLayers)
    {
      items.add(LayerBottomSheetItem.create(requireContext(), layer, this::onItemClick));
    }
    return items;
  }

  private void onItemClick(@NonNull View v, @NonNull LayerBottomSheetItem item)
  {
    Mode mode = item.getMode();
    Context context = v.getContext();
    if (mode == Mode.LIVE_TRANSIT && !mode.isEnabled(context) && LiveLayers.getTransportVicKey(context) == null)
    {
      // Melbourne needs a key; Queensland doesn't, so the layer can also be turned on without one.
      TransportKeyDialog.show(context, () -> toggle(v, mode));
      return;
    }
    toggle(v, mode);
  }

  private void toggle(@NonNull View v, @NonNull Mode mode)
  {
    final Context context = v.getContext();
    SharedPropertiesUtils.setLayerMarkerShownForLayerMode(mode);
    mode.setEnabled(context, !mode.isEnabled(context));
    // TODO: dirty hack :(
    if (mode == Mode.OUTDOORS)
      ThemeSwitcher.INSTANCE.synchronizeMapStyle(v.getContext(), true);
    mAdapter.notifyDataSetChanged();
    mMapButtonsController.updateLayerButton();
    if (mode == Mode.ISOLINES && MwmApplication.from(context).getIsolinesManager().shouldShowNotification())
      Utils.showSnackbar(context, v.getRootView(), R.string.isolines_toast_zooms_1_10);
  }

  private void closeLayerBottomSheet()
  {
    MenuBottomSheetFragment bottomSheet =
        (MenuBottomSheetFragment) requireActivity().getSupportFragmentManager().findFragmentByTag(LAYERS_MENU_ID);
    if (bottomSheet != null)
      bottomSheet.dismiss();
  }
}
