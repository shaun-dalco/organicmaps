package app.organicmaps.live;

import android.graphics.Color;
import androidx.annotation.NonNull;
import java.util.HashMap;
import java.util.Map;

/** Metro train line names and group colours, keyed by the line code in GTFS route ids. */
final class MelbourneLines
{
  static final int TRAM_GREEN = Color.rgb(0x78, 0xBE, 0x20);
  private static final int BURNLEY = Color.rgb(0x15, 0x2C, 0x6B);
  private static final int CAULFIELD = Color.rgb(0x27, 0x9F, 0xD5);
  private static final int CLIFTON_HILL = Color.rgb(0xBE, 0x10, 0x14);
  private static final int NORTHERN = Color.rgb(0xF2, 0xA9, 0x00);
  private static final int CROSS_CITY = Color.rgb(0x02, 0x84, 0x30);
  private static final int SANDRINGHAM = Color.rgb(0xF1, 0x78, 0xAF);
  private static final int OTHER = Color.rgb(0x5F, 0x6A, 0x72);

  private static final Map<String, String> NAMES = new HashMap<>();
  private static final Map<String, Integer> COLORS = new HashMap<>();

  private static void line(String code, String name, int color)
  {
    NAMES.put(code, name);
    COLORS.put(code, color);
  }

  static
  {
    line("ALM", "Alamein", BURNLEY);
    line("BEG", "Belgrave", BURNLEY);
    line("GWY", "Glen Waverley", BURNLEY);
    line("LIL", "Lilydale", BURNLEY);
    line("CBE", "Cranbourne", CAULFIELD);
    line("PKM", "Pakenham", CAULFIELD);
    line("HBE", "Hurstbridge", CLIFTON_HILL);
    line("MDD", "Mernda", CLIFTON_HILL);
    line("CGB", "Craigieburn", NORTHERN);
    line("SUY", "Sunbury", NORTHERN);
    line("UFD", "Upfield", NORTHERN);
    line("FKN", "Frankston", CROSS_CITY);
    line("WER", "Werribee", CROSS_CITY);
    line("WIL", "Williamstown", CROSS_CITY);
    line("STY", "Stony Point", CROSS_CITY);
    line("SHM", "Sandringham", SANDRINGHAM);
    line("RCE", "Flemington Racecourse", NORTHERN);
  }

  private MelbourneLines() {}

  static int trainColor(@NonNull String code)
  {
    final Integer c = COLORS.get(code);
    return c == null ? OTHER : c;
  }

  @NonNull
  static String trainLineName(@NonNull String code)
  {
    final String name = NAMES.get(code);
    return name == null ? code : name;
  }
}
