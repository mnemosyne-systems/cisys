/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * Buffers build output into fixed-size chunks and uploads them in order. It honours the server's
 * Retry-After, recovers from a lost response when the server already has the chunk, and stops after
 * the first unrecoverable error so the build is never blocked by logging.
 */
final class AgentLogUploader {
  interface Sink {
    long upload(long offset, String sha256, byte[] data) throws Exception;
  }

  private final Sink sink;
  private final int chunkBytes;
  private final AgentCancellation cancellation;
  private byte[] buffer = new byte[0];
  private long offset;
  private Throwable failure;

  AgentLogUploader(Sink sink, int chunkBytes, long initialOffset) {
    this(sink, chunkBytes, initialOffset, null);
  }

  AgentLogUploader(Sink sink, int chunkBytes, long initialOffset, AgentCancellation cancellation) {
    this.sink = sink;
    this.chunkBytes = Math.max(1, chunkBytes);
    this.offset = Math.max(0, initialOffset);
    this.cancellation = cancellation;
  }

  synchronized void append(byte[] bytes, int off, int len) {
    if (failure != null || len <= 0) {
      return;
    }
    byte[] next = Arrays.copyOf(buffer, buffer.length + len);
    System.arraycopy(bytes, off, next, buffer.length, len);
    buffer = next;
    uploadFullChunks();
  }

  synchronized void flush() {
    if (failure != null) {
      return;
    }
    uploadFullChunks();
    if (buffer.length > 0 && failure == null) {
      byte[] data = buffer;
      buffer = new byte[0];
      try {
        upload(data);
      } catch (Exception e) {
        failure = e;
      }
    }
  }

  synchronized Throwable failure() {
    return failure;
  }

  synchronized long uploadedBytes() {
    return offset;
  }

  private void uploadFullChunks() {
    while (buffer.length >= chunkBytes && failure == null) {
      byte[] data = Arrays.copyOf(buffer, chunkBytes);
      buffer = Arrays.copyOfRange(buffer, chunkBytes, buffer.length);
      try {
        upload(data);
      } catch (Exception e) {
        failure = e;
      }
    }
  }

  private void upload(byte[] data) throws Exception {
    String sha = sha256(data);
    while (true) {
      try {
        offset = sink.upload(offset, sha, data);
        return;
      } catch (AgentTransport.Gap gap) {
        if (gap.expectedOffset == offset + data.length) {
          // The server already stored this chunk; the previous response was lost.
          offset += data.length;
          return;
        }
        if (gap.expectedOffset != offset) {
          throw gap;
        }
      } catch (AgentTransport.Retry retry) {
        Thread.sleep(Math.max(1, retry.seconds) * 1000L);
      } catch (AgentTransport.Fatal fatal) {
        if (cancellation != null) {
          cancellation.requestCancel();
        }
        throw fatal;
      }
    }
  }

  static String sha256(byte[] data) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
