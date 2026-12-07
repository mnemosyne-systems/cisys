/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentLogUploaderTest {
  private record Chunk(long offset, String sha, byte[] data) {}

  private static final class FakeSink implements AgentLogUploader.Sink {
    final List<Chunk> chunks = new ArrayList<>();
    long offset;

    @Override
    public long upload(long offset, String sha256, byte[] data) {
      chunks.add(new Chunk(offset, sha256, data));
      this.offset = offset + data.length;
      return this.offset;
    }
  }

  @Test
  void buffersIntoOrderedChunksWithChecksums() {
    FakeSink sink = new FakeSink();
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] text = "abcdefghij".getBytes(StandardCharsets.UTF_8);
    uploader.append(text, 0, text.length);
    uploader.flush();

    assertEquals(List.of(0L, 4L, 8L), sink.chunks.stream().map(Chunk::offset).toList());
    assertEquals("abcd", new String(sink.chunks.get(0).data(), StandardCharsets.UTF_8));
    assertEquals("ij", new String(sink.chunks.get(2).data(), StandardCharsets.UTF_8));
    for (Chunk chunk : sink.chunks) {
      assertEquals(AgentLogUploader.sha256(chunk.data()), chunk.sha());
    }
    assertEquals(10, uploader.uploadedBytes());
    assertNull(uploader.failure());
  }

  @Test
  void aLostResponseAfterTheServerStoredTheChunkIsTreatedAsSuccess() {
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          throw new AgentTransport.Gap(offset + data.length);
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertNull(uploader.failure());
    assertEquals(4, uploader.uploadedBytes());
  }

  @Test
  void aRetryAfterIsWaitedOutAndThenResentAtTheSameOffset() {
    List<Long> offsets = new ArrayList<>();
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          offsets.add(offset);
          if (offsets.size() == 1) {
            throw new AgentTransport.Retry(0);
          }
          return offset + data.length;
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertEquals(List.of(0L, 0L), offsets);
    assertEquals(4, uploader.uploadedBytes());
  }

  @Test
  void anUnrecoverableGapIsReportedAsAFailure() {
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          throw new AgentTransport.Gap(99);
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertTrue(uploader.failure() instanceof AgentTransport.Gap);
  }

  @Test
  void resumingStartsAtTheServersExistingOffset() {
    FakeSink sink = new FakeSink();
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 12);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertEquals(12L, sink.chunks.get(0).offset());
    assertEquals(16, uploader.uploadedBytes());
  }

  @Test
  void aFatalUploadCancelsTheBuild() {
    AgentCancellation cancellation = new AgentCancellation(1);
    AgentLogUploader.Sink sink =
        (offset, sha, data) -> {
          throw new AgentTransport.Fatal(404, "The build is gone");
        };
    AgentLogUploader uploader = new AgentLogUploader(sink, 4, 0, cancellation);
    byte[] data = "abcd".getBytes(StandardCharsets.UTF_8);
    uploader.append(data, 0, data.length);
    uploader.flush();
    assertTrue(uploader.failure() instanceof AgentTransport.Fatal);
    assertTrue(cancellation.isCancelled(), "a fatal log rejection must cancel the build");
  }
}
