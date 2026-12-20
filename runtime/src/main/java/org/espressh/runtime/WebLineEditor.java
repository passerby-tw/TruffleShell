package org.espressh.runtime;

import java.io.IOError;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.espressh.core.VirtualTerminalService;
import org.espressh.core.VirtualTerminalService.EditedLine;
import org.espressh.core.VirtualTerminalService.KeyInput;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.UserInterruptException;
import org.jline.reader.impl.completer.StringsCompleter;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.Size;
import org.jline.terminal.impl.LineDisciplineTerminal;
import org.jline.utils.InfoCmp;
import org.jline.utils.NonBlocking;
import org.jline.utils.NonBlockingInputStream;
import org.jline.utils.NonBlockingReader;

/** Per-VT JLine state. Only the foreground shell's readLine call drives input. */
final class WebLineEditor implements VirtualTerminalService.LineEditor, AutoCloseable {
  private static final List<String> DEFAULT_COMMANDS =
      List.of(
          "alias", "cat", "cd", "echo", "edit", "exit", "export", "head", "jar", "java", "javac",
          "javadoc", "javap", "jobs", "js", "kill", "ls", "ps", "pwd", "python",
          "runtime", "shutdown", "sort", "tail", "top", "tsh", "unalias", "uniq", "unset",
          "wait", "wasm", "wc");

  private final Keys keys = new Keys();
  private final LineDisciplineTerminal terminal;
  private final DefaultHistory history = new DefaultHistory();
  private NonBlockingReader decoded;
  private LineReader reader;
  private final AtomicBoolean closed = new AtomicBoolean();

  WebLineEditor(long vtId, int cols, int rows, OutputStream display) throws IOException {
    String name = "web-" + vtId;
    // ExternalTerminal normally pumps stdin in the background. Use its base terminal
    // for display and raw-mode attributes, and pull UTF-8 directly from the VT.
    terminal = new LineDisciplineTerminal(name, "xterm-256color", display, StandardCharsets.UTF_8) {
      @Override protected void parseInfoCmp() {
        // Use only the bundled description. JLine's default lookup may launch infocmp.
        InfoCmp.parseInfoCmp(InfoCmp.getDefaultInfoCmp("xterm-256color"), bools, ints, strings);
      }

      @Override public NonBlockingReader reader() { return decoded; }
    };
    try {
      terminal.setSize(new Size(cols, rows));
      resetReader();
    } catch (RuntimeException | Error failure) {
      close();
      throw failure;
    }
  }

  private void resetReader() {
    // Cancellation can leave half an escape sequence in BindingReader or an
    // incomplete UTF-8 sequence in the decoder. Keep only this VT's history.
    decoded = NonBlocking.nonBlocking(terminal.getName(), keys, StandardCharsets.UTF_8);
    reader = LineReaderBuilder.builder()
        .terminal(terminal)
        .history(history)
        .completer(new StringsCompleter(DEFAULT_COMMANDS))
        .option(LineReader.Option.DISABLE_EVENT_EXPANSION, true)
        .option(LineReader.Option.BRACKETED_PASTE, false)
        .option(LineReader.Option.AUTO_FRESH_LINE, false)
        .option(LineReader.Option.ERASE_LINE_ON_FINISH, false)
        .build();
  }

  @Override
  public EditedLine readLine(String prompt, KeyInput input) throws IOException {
    if (closed.get()) return new EditedLine("", true, false);
    if (reader == null) resetReader();
    keys.input = input;
    boolean accepted = false;
    try {
      String line = reader.readLine(prompt);
      accepted = true;
      return new EditedLine(line, false, false);
    } catch (UserInterruptException interrupted) {
      return new EditedLine("", false, true);
    } catch (EndOfFileException eof) {
      // EOF applies to this read, so a nested shell can return to its parent.
      return new EditedLine("", true, false);
    } catch (UncheckedIOException failure) {
      throw failure.getCause();
    } catch (IOError failure) {
      // BindingReader wraps the IOException used by VTS to release a blocked endpoint.
      if (failure.getCause() instanceof IOException io) throw io;
      throw failure;
    } finally {
      if (!accepted) reader = null;
      keys.input = null;
      keys.peeked = NonBlockingInputStream.READ_EXPIRED;
    }
  }

  void resize(int cols, int rows) {
    if (!closed.get()) terminal.setSize(new Size(cols, rows));
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) return;
    try {
      terminal.close();
    } catch (IOException ignored) {
      // Closing an already-disconnected display is harmless.
    }
  }

  private static final class Keys extends NonBlockingInputStream {
    private KeyInput input;
    private int peeked = READ_EXPIRED;

    @Override public int read(long timeout, boolean peek) throws IOException {
      if (input == null) return EOF;
      int value = peeked == READ_EXPIRED ? input.read(timeout) : peeked;
      peeked = peek ? value : READ_EXPIRED;
      if (value == 3) throw new UserInterruptException("");
      return value == KeyInput.TIMEOUT ? READ_EXPIRED : value;
    }

    // A bulk read must never take bytes past Enter into JLine's private decoder.
    @Override public int readBuffered(byte[] data, int off, int len, long timeout) throws IOException {
      if (len == 0) return 0;
      int value = read(timeout, false);
      if (value < 0) return value;
      data[off] = (byte) value;
      return 1;
    }
  }
}
