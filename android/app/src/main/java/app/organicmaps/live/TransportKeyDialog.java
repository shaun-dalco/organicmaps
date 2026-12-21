package app.organicmaps.live;

import android.content.Context;
import android.text.InputType;
import android.widget.EditText;
import android.widget.FrameLayout;
import androidx.annotation.NonNull;
import app.organicmaps.R;
import app.organicmaps.sdk.overlay.LiveLayers;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/** Asks once for the Transport Victoria Open Data API key needed by the trains and trams layer. */
public final class TransportKeyDialog
{
  private TransportKeyDialog() {}

  public static void show(@NonNull Context context, @NonNull Runnable onSaved)
  {
    final EditText input = new EditText(context);
    input.setHint(R.string.live_transit_key_hint);
    input.setSingleLine(true);
    input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
    final FrameLayout container = new FrameLayout(context);
    final int pad = (int) (20 * context.getResources().getDisplayMetrics().density);
    container.setPadding(pad, pad / 2, pad, 0);
    container.addView(input);

    new MaterialAlertDialogBuilder(context, R.style.MwmTheme_AlertDialog)
        .setTitle(R.string.live_transit_key_title)
        .setMessage(R.string.live_transit_key_message)
        .setView(container)
        .setPositiveButton(R.string.ok, (dialog, which) -> {
          final String key = input.getText().toString().trim();
          if (key.isEmpty())
            return;
          LiveLayers.setTransportVicKey(context, key);
          onSaved.run();
        })
        .setNegativeButton(R.string.cancel, null)
        .show();
  }
}
