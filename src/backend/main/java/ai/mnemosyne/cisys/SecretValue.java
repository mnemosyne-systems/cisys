/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;

/**
 * Wraps a resolved credential secret so it is never exposed via {@link #toString()}, and zeroes its
 * character buffer on {@link #close()}.
 */
public final class SecretValue implements AutoCloseable {
  private final char[] value;
  private volatile boolean closed;

  private SecretValue(char[] value) {
    this.value = value.clone();
  }

  /** Wraps {@code value}, or returns {@code null} when {@code value} is {@code null}. */
  public static SecretValue of(String value) {
    return value == null ? null : new SecretValue(value.toCharArray());
  }

  /** Wraps {@code value}, or returns {@code null} when {@code value} is {@code null}. */
  public static SecretValue of(char[] value) {
    return value == null ? null : new SecretValue(value);
  }

  /**
   * Builds a JGit credentials provider for this secret. Callers should call {@link
   * UsernamePasswordCredentialsProvider#clear()} once the Git operation finishes.
   */
  public UsernamePasswordCredentialsProvider jgitCredentials() {
    if (closed) {
      throw new IllegalStateException("Secret value has already been closed");
    }
    return new UsernamePasswordCredentialsProvider("oauth2", value);
  }

  /** UTF-8 bytes of the secret for log masking; callers should zero the returned array. */
  byte[] utf8Bytes() {
    if (closed) {
      throw new IllegalStateException("Secret value has already been closed");
    }
    ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(value));
    byte[] bytes = new byte[encoded.remaining()];
    encoded.get(bytes);
    if (encoded.hasArray()) {
      Arrays.fill(encoded.array(), (byte) 0);
    }
    return bytes;
  }

  /** Compares contents without materializing a {@link String}; used by tests. */
  boolean contentEquals(String expected) {
    if (closed || expected == null || value.length != expected.length()) {
      return false;
    }
    int diff = 0;
    for (int i = 0; i < value.length; i++) {
      diff |= value[i] ^ expected.charAt(i);
    }
    return diff == 0;
  }

  /** Returns a constant marker so logging or string concatenation never exposes the secret. */
  @Override
  public String toString() {
    return "[REDACTED]";
  }

  /** Zeroes the backing character array. */
  @Override
  public void close() {
    if (!closed) {
      closed = true;
      Arrays.fill(value, '\0');
    }
  }
}
