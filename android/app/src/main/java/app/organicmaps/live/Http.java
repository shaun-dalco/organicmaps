package app.organicmaps.live;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Small blocking HTTP GET helper for the live layers; call it from a background thread. */
final class Http
{
  static final class HttpException extends IOException
  {
    final int code;

    HttpException(int code, @NonNull String url)
    {
      super("HTTP " + code + " for " + url);
      this.code = code;
    }
  }

  private static final int TIMEOUT_MS = 15_000;
  private static final String USER_AGENT = "OrganicMaps-LiveLayers/1.0 (+https://github.com/organicmaps/organicmaps)";

  private Http() {}

  @NonNull
  static byte[] get(@NonNull String url, @Nullable String headerName, @Nullable String headerValue) throws IOException
  {
    final HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
    try
    {
      conn.setConnectTimeout(TIMEOUT_MS);
      conn.setReadTimeout(TIMEOUT_MS);
      conn.setRequestProperty("User-Agent", USER_AGENT);
      if (headerName != null && headerValue != null)
        conn.setRequestProperty(headerName, headerValue);
      final int code = conn.getResponseCode();
      if (code != HttpURLConnection.HTTP_OK)
        throw new HttpException(code, url);
      try (InputStream in = conn.getInputStream())
      {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        final byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) != -1)
          out.write(buf, 0, n);
        return out.toByteArray();
      }
    }
    finally
    {
      conn.disconnect();
    }
  }

  @NonNull
  static byte[] get(@NonNull String url) throws IOException
  {
    return get(url, null, null);
  }
}
