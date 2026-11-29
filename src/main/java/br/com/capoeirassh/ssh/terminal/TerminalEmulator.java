package br.com.capoeirassh.ssh.terminal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * xterm-256color terminal emulator.
 * Thread-safe: all public methods are synchronized.
 */
public class TerminalEmulator {

    // -----------------------------------------------------------------------
    // Constants
    // -----------------------------------------------------------------------
    public static final int DEFAULT_COLOR  = -1;
    public static final int MAX_SCROLLBACK = 10_000;
    /** Caps OSC/DCS/PM/APC string payload growth if a server never sends the terminator. */
    // Large enough for OSC 52 clipboard writes (base64 ≈ 4/3 of the text) without letting one
    // string hold an unbounded amount of memory; every other OSC is far shorter.
    private static final int MAX_OSC_LEN   = 262_144;
    /** Caps CSI parameter count so a hostile server streaming endless ';' can't OOM the JVM. */
    private static final int MAX_CSI_PARAMS = 32;
    /** Distinct unhandled sequences reported per emulator before going quiet — a hostile or
     *  buggy server cannot make the log, or this set, grow without bound. */
    private static final int MAX_UNHANDLED_KEYS = 200;
    /** Caps a single CSI parameter value so a long digit run can't overflow int. */
    private static final int MAX_CSI_PARAM_VALUE = 65_535;

    private static final int[] PALETTE = buildPalette();

    // -----------------------------------------------------------------------
    // Parser states
    // -----------------------------------------------------------------------
    private enum State { NORMAL, ESC, ESC_INTER, CSI, OSC, OSC_ESC }

    // -----------------------------------------------------------------------
    // Buffers
    // -----------------------------------------------------------------------
    private int rows;
    private int cols;

    private TerminalCell[][] primaryBuffer;
    private TerminalCell[][] alternateBuffer;
    private TerminalCell[][] activeBuffer;

    private final List<TerminalCell[]> scrollback = new ArrayList<>();

    // -----------------------------------------------------------------------
    // Cursor
    // -----------------------------------------------------------------------
    private int     cursorRow;
    private int     cursorCol;
    private boolean wrapPending = false;
    // IRM (CSI 4 h): printing shifts the rest of the line right instead of overwriting it.
    private boolean insertMode  = false;

    // The last graphic code point written, as it arrived (before any line-drawing mapping), for
    // REP (CSI n b). -1 means "nothing to repeat" — at power-on/reset, or when the last thing
    // written has no column of its own.
    private int lastPrintedCp = -1;

    // Saved cursor (ESC 7 / ESC 8). DECSC saves more than the position: the SGR attributes, the
    // character-set selection and origin mode all travel with it, and a program that swaps
    // charset between a save and a restore relies on the restore putting it back.
    private int          savedRow;
    private int          savedCol;
    private boolean      savedG0LineDrawing;
    private boolean      savedG1LineDrawing;
    private boolean      savedUseG1;
    private boolean      savedOriginMode;
    private final TerminalCell savedAttrs = new TerminalCell();

    // Saved state for alternate buffer switch (ESC[?1049h / ESC[?1049l)
    private int          altSavedRow;
    private int          altSavedCol;
    private int          altSavedScrollTop;
    private int          altSavedScrollBottom;
    private boolean      altSavedG0LineDrawing;
    private boolean      altSavedG1LineDrawing;
    private boolean      altSavedUseG1;
    private boolean      altSavedAppCursorKeys;
    private final TerminalCell altSavedAttrs = new TerminalCell();
    // True once an alternate-screen entry has saved the cursor; DECRST 1049 may restore it again
    // even when already back on the normal screen (see exitAltScreen1049).
    private boolean      altCursorSaved;

    // -----------------------------------------------------------------------
    // Scroll region (0-based, inclusive)
    // -----------------------------------------------------------------------
    private int scrollTop;
    private int scrollBottom;

    // -----------------------------------------------------------------------
    // Current SGR attributes (template for new cells)
    // -----------------------------------------------------------------------
    private final TerminalCell currentAttrs = new TerminalCell();

    // -----------------------------------------------------------------------
    // Parser state
    // -----------------------------------------------------------------------
    private State           state      = State.NORMAL;
    private final List<Integer> params = new ArrayList<>();
    private final StringBuilder oscBuffer = new StringBuilder();
    private boolean         csiPrivate       = false;
    private boolean         csiIntermediate  = false; // intermediate bytes 0x20-0x2F seen in CSI
    // What csiPrivate / csiIntermediate stood for, kept only so an unhandled sequence can be
    // reported in full: the '?', '>', '<' or '=' that opened it (0 = none) and its intermediates.
    private int             csiPrefix        = 0;
    private final StringBuilder csiInterBytes = new StringBuilder();
    // Introducer of the OSC/DCS/APC/PM/SOS string currently being swallowed (']', 'P', '_', '^',
    // 'X' or 'k'); 0 when none is open.
    private int             stringIntro      = 0;
    // Intermediate bytes of an "ESC <intermediates> <final>" sequence still being read.
    private final StringBuilder escInterBytes = new StringBuilder();
    // Colon-separated sub-parameters of the CSI being read (ECMA-48 §5.4.2), keyed by the index
    // of the parameter they belong to — e.g. "38:2::255:0:0" gives params[0]=38 with sub-params
    // [2, 0, 255, 0, 0]. csiInSub: the digits now arriving belong to the last sub-parameter.
    private final java.util.Map<Integer, List<Integer>> csiSubs = new java.util.HashMap<>();
    private boolean         csiInSub         = false;
    private static final int MAX_CSI_SUBPARAMS = 8;

    // -----------------------------------------------------------------------
    // Charset (G0 / G1)
    // -----------------------------------------------------------------------
    private boolean g0LineDrawing = false;
    private boolean g1LineDrawing = false;
    private boolean useG1         = false;

    /** Horizontal tab stops, one flag per column. Programs move these around with HTS (ESC H)
     *  and TBC (CSI g), so TAB can't just be arithmetic on a fixed interval. */
    private boolean[] tabStops = new boolean[0];

    // -----------------------------------------------------------------------
    // Terminal modes
    // -----------------------------------------------------------------------
    private boolean appCursorKeys  = false;
    private boolean cursorVisible  = true;
    /** DECSET 2004. When on, the program wants pasted text wrapped in ESC[200~ / ESC[201~ so it
     *  can tell a paste from typing — readline enables it by default, and without the markers a
     *  pasted newline is indistinguishable from Enter, so the shell runs each line on arrival
     *  instead of leaving the whole thing in the edit buffer. */
    private boolean bracketedPaste = false;
    /** DECOM (ESC[?6h). When set, CUP/HVP row coordinates are relative to the scrolling region's
     *  top margin instead of the screen, and the cursor is confined to the region. */
    private boolean originMode = false;
    /** DECAWM (ESC[?7h/l), on by default. When off, writing past the right margin overwrites the
     *  last column instead of continuing on the next line. */
    private boolean autoWrap = true;
    private boolean altBufferActive = false;

    // -----------------------------------------------------------------------
    // UTF-8 incremental decoder
    // -----------------------------------------------------------------------
    private int utf8Remaining  = 0;
    private int utf8Codepoint  = 0;


    // -----------------------------------------------------------------------
    // Listeners
    // -----------------------------------------------------------------------
    @FunctionalInterface public interface DataListener      { void onData(byte[] data); }
    @FunctionalInterface public interface ChangeListener   { void onChange(); }
    @FunctionalInterface public interface AltBufferListener { void onAltBufferChanged(boolean active); }
    @FunctionalInterface public interface TitleListener     { void onTitleChanged(String title); }
    /** Fired when the remote requests 80/132-column mode via DECCOLM. The emulator has already
     *  resized its own buffer by the time this runs; the listener's job is to resize the window
     *  to match. Called while holding this emulator's lock — implementations must hand off
     *  asynchronously (Display.asyncExec), never block. */
    @FunctionalInterface public interface ColumnModeListener { void onColumnModeChanged(int cols); }
    /** Told about each distinct escape sequence the emulator received but does nothing with, so
     *  gaps show up in the log instead of as a silent misrender. One call per distinct sequence
     *  per emulator, capped (see {@link #MAX_UNHANDLED_KEYS}); the text carries only codes and
     *  parameters, never the payload of an OSC/DCS string. Called while holding this emulator's
     *  lock — implementations must be quick and must not call back into the emulator. */
    @FunctionalInterface public interface UnhandledListener { void onUnhandled(String description); }
    /** OSC 52: the remote program asked to put {@code text} on the local clipboard. Write-only —
     *  reading the clipboard back is never offered. Called while holding this emulator's lock;
     *  implementations must hand off to the UI thread. */
    @FunctionalInterface public interface ClipboardListener { void onClipboardWrite(String text); }

    private DataListener      dataListener;
    private ChangeListener    changeListener;
    private AltBufferListener altBufferListener;
    private TitleListener     titleListener;
    private ColumnModeListener columnModeListener;
    private UnhandledListener unhandledListener;

    // What the emulator can't know on its own, supplied by the UI so that queries can be answered:
    // the default colours (OSC 10/11/12) and the character cell size in pixels (CSI 14/16 t).
    private int reportFgRgb = 0xC0C0C0;
    private int reportBgRgb = 0x000000;
    private int cellPixelW  = 0;
    private int cellPixelH  = 0;
    // Last window title set by OSC 0/2, and the stack XTWINOPS 22/23 push it to and pop it from.
    private String currentTitle = "";
    private final java.util.ArrayDeque<String> titleStack = new java.util.ArrayDeque<>();
    private static final int MAX_TITLE_STACK = 10;
    // Whether the OSC being finished ended with BEL rather than ST — replies mirror it, as xterm's do.
    private boolean oscEndedByBel = false;
    // The string being read outgrew MAX_OSC_LEN and was cut: never act on a truncated payload.
    private boolean oscOverflow = false;

    // Mouse reporting, as requested by the remote program (DECSET 9/1000/1002/1003 for which
    // events, 1005/1006/1015 for how they are encoded); 0 = off / legacy encoding.
    private int     mouseMode     = 0;
    private int     mouseEncoding = 0;
    private boolean focusEvents   = false;   // DECSET 1004
    private boolean altScroll     = false;   // DECSET 1007: wheel sends arrow keys on the alt screen
    private ClipboardListener clipboardListener;
    private boolean allowClipboardWrite = false;
    /** Distinct unhandled sequences already reported, so each is reported once. */
    private final Set<String> reportedUnhandled = new HashSet<>();
    private boolean unhandledCapped = false;
    /** Gates DECCOLM (see SessionInfo.allowColumnMode) — when false the sequence is ignored
     *  outright, so a remote can't resize the window. */
    private boolean allowColumnMode = false;
    /** When true, LF/VT/FF also return the cursor to column 0 ("implicit CR in every LF", as in
     *  PuTTY). A PTY-backed remote gets that from the tty line discipline's ONLCR, but a raw
     *  serial device that prints a bare "\n" (Arduino/ESP32 firmware, most embedded printf) does
     *  not, so every following line would start where the previous one ended. Display only —
     *  nothing about what is sent changes. */
    private boolean implicitCrOnLf = false;

    /** Queued terminal responses (DSR, DA, XTWINOPS). Populated inside processBytes;
     *  drained by the caller after the lock is released to avoid I/O under the lock. */
    private final ConcurrentLinkedQueue<byte[]> pendingResponses = new ConcurrentLinkedQueue<>();

    // -----------------------------------------------------------------------
    // Construction
    // -----------------------------------------------------------------------
    public TerminalEmulator(int cols, int rows) {
        this.cols = Math.max(1, cols);
        this.rows = Math.max(1, rows);
        initBuffers();
        resetState();
    }

    // -----------------------------------------------------------------------
    // Init
    // -----------------------------------------------------------------------
    private void initBuffers() {
        primaryBuffer   = allocBuffer(rows, cols);
        alternateBuffer = allocBuffer(rows, cols);
        activeBuffer    = primaryBuffer;
    }

    private static TerminalCell[][] allocBuffer(int r, int c) {
        TerminalCell[][] b = new TerminalCell[r][c];
        for (int i = 0; i < r; i++)
            for (int j = 0; j < c; j++)
                b[i][j] = new TerminalCell();
        return b;
    }

    private void resetState() {
        cursorRow    = 0;
        cursorCol    = 0;
        wrapPending  = false;
        lastPrintedCp = -1;
        altCursorSaved = false;
        insertMode    = false;
        mouseMode     = 0;
        mouseEncoding = 0;
        focusEvents   = false;
        altScroll     = false;
        scrollTop    = 0;
        scrollBottom = rows - 1;
        currentAttrs.clear();
        g0LineDrawing = false;
        g1LineDrawing = false;
        useG1         = false;
        appCursorKeys = false;
        cursorVisible = true;
        // RIS clears this too: the mode belongs to the program that asked for it, and a stale
        // "on" would make us wrap pastes in markers a plain shell would echo as literal text.
        bracketedPaste = false;
        originMode     = false;
        autoWrap       = true;   // DECAWM is set at power-on
        resetTabStops();   // RIS restores the default every-8-columns stops
    }

    // -----------------------------------------------------------------------
    // Listeners
    // -----------------------------------------------------------------------
    public synchronized void setDataListener(DataListener l)         { this.dataListener = l; }
    public synchronized void setChangeListener(ChangeListener l)     { this.changeListener = l; }
    public synchronized void setAltBufferListener(AltBufferListener l) { this.altBufferListener = l; }
    public synchronized void setTitleListener(TitleListener l)       { this.titleListener = l; }
    public synchronized void setColumnModeListener(ColumnModeListener l) { this.columnModeListener = l; }
    public synchronized void setUnhandledListener(UnhandledListener l) { this.unhandledListener = l; }
    /** Default text/background colours (0xRRGGBB), reported to OSC 10/11/12 queries. */
    public synchronized void setReportedColors(int fgRgb, int bgRgb) { reportFgRgb = fgRgb; reportBgRgb = bgRgb; }
    /** Character cell size in pixels, reported to CSI 14 t / CSI 16 t; 0 = unknown (not answered). */
    public synchronized void setCellPixelSize(int w, int h)        { cellPixelW = w; cellPixelH = h; }
    public synchronized void setClipboardListener(ClipboardListener l) { this.clipboardListener = l; }
    /** Gates OSC 52 clipboard writes (see SessionInfo.allowClipboardWrite) — off by default;
     *  while off, the sequence is ignored and logged. */
    public synchronized void setAllowClipboardWrite(boolean on) { this.allowClipboardWrite = on; }

    /** True while the remote program wants mouse events (and so a click is not a selection). */
    public synchronized boolean isMouseReporting() { return mouseMode != 0; }
    /** True when motion with no button held should be reported too (DECSET 1003). */
    public synchronized boolean wantsAllMotion()   { return mouseMode == 1003; }
    /** True when motion with a button held should be reported (DECSET 1002 or 1003). */
    public synchronized boolean wantsDragMotion()  { return mouseMode == 1002 || mouseMode == 1003; }
    public synchronized boolean isFocusReporting() { return focusEvents; }
    /** Alternate scroll (DECSET 1007): on the alternate screen, with mouse reporting off, the
     *  wheel should send cursor-up/down keys so pagers like less scroll instead of doing nothing. */
    public synchronized boolean isAltScrollActive() { return altScroll && altBufferActive && mouseMode == 0; }

    /** Mouse buttons as reported to the remote side. */
    public static final int MOUSE_LEFT = 0, MOUSE_MIDDLE = 1, MOUSE_RIGHT = 2,
                            MOUSE_WHEEL_UP = 64, MOUSE_WHEEL_DOWN = 65, MOUSE_NONE = 3;
    /** Modifier bits, as xterm adds them to the button code. */
    public static final int MOUSE_MOD_SHIFT = 4, MOUSE_MOD_META = 8, MOUSE_MOD_CTRL = 16;

    /**
     * Encodes one mouse event for the remote side, in the mode and encoding it asked for, or
     * returns null when that event is not to be reported (tracking off, X10 mode and this is not
     * a press, plain-button mode and this is motion, or a coordinate the legacy encoding cannot
     * carry). {@code col}/{@code row} are 0-based screen cells.
     *
     * @param button  MOUSE_LEFT/MIDDLE/RIGHT, MOUSE_WHEEL_UP/DOWN, or MOUSE_NONE for motion
     *                with no button held
     * @param release true for a button release
     * @param motion  true for a movement event
     * @param mods    MOUSE_MOD_* bits
     */
    public synchronized byte[] encodeMouseEvent(int button, boolean release, boolean motion,
                                                int col, int row, int mods) {
        if (mouseMode == 0) return null;
        boolean wheel = button == MOUSE_WHEEL_UP || button == MOUSE_WHEEL_DOWN;
        if (mouseMode == 9 && (release || motion || wheel)) return null;   // X10: presses only
        if (motion && mouseMode == 1000) return null;
        if (motion && button == MOUSE_NONE && mouseMode != 1003) return null;
        if (release && wheel) return null;                                  // wheels have no release
        col = Math.max(0, Math.min(col, cols - 1));
        row = Math.max(0, Math.min(row, rows - 1));

        int cb = button + (mouseMode == 9 ? 0 : mods) + (motion ? 32 : 0);
        if (mouseEncoding == 1006) {   // SGR: the release keeps its button, final byte 'm'
            return ("\033[<" + cb + ";" + (col + 1) + ";" + (row + 1) + (release ? 'm' : 'M'))
                .getBytes(StandardCharsets.US_ASCII);
        }
        if (release) cb = MOUSE_NONE + mods;   // the other encodings can't tell which was released
        if (mouseEncoding == 1015) {   // urxvt: decimal, still offset by 32
            return ("\033[" + (cb + 32) + ";" + (col + 1) + ";" + (row + 1) + "M")
                .getBytes(StandardCharsets.US_ASCII);
        }
        if (mouseEncoding == 1005) {   // UTF-8: like legacy, coordinates as UTF-8 characters
            if (col + 33 > 2047 || row + 33 > 2047) return null;
            String s = "\033[M" + (char) (cb + 32) + (char) (col + 33) + (char) (row + 33);
            return s.getBytes(StandardCharsets.UTF_8);
        }
        // Legacy X10/X11: one byte each, so coordinates past 223 cannot be expressed at all.
        if (col + 33 > 255 || row + 33 > 255) return null;
        return new byte[] { 0x1B, '[', 'M', (byte) (cb + 32), (byte) (col + 33), (byte) (row + 33) };
    }
    public synchronized void setAllowColumnMode(boolean on)          { this.allowColumnMode = on; }
    public synchronized void setImplicitCrOnLf(boolean on)           { this.implicitCrOnLf = on; }

    // -----------------------------------------------------------------------
    // Resize
    // -----------------------------------------------------------------------
    public synchronized void resize(int newCols, int newRows) {
        newCols = Math.max(1, newCols);
        newRows = Math.max(1, newRows);
        if (newCols == cols && newRows == rows) return;

        TerminalCell[][] newPrimary   = allocBuffer(newRows, newCols);
        TerminalCell[][] newAlternate = allocBuffer(newRows, newCols);

        int commonRows = Math.min(rows, newRows);
        int commonCols = Math.min(cols, newCols);
        for (int r = 0; r < commonRows; r++)
            for (int c = 0; c < commonCols; c++) {
                newPrimary[r][c].copyFrom(primaryBuffer[r][c]);
                newAlternate[r][c].copyFrom(alternateBuffer[r][c]);
            }

        this.cols = newCols;
        this.rows = newRows;
        primaryBuffer   = newPrimary;
        alternateBuffer = newAlternate;
        activeBuffer    = altBufferActive ? alternateBuffer : primaryBuffer;

        cursorRow    = Math.min(cursorRow,    rows - 1);
        cursorCol    = Math.min(cursorCol,    cols - 1);
        scrollTop    = 0;
        scrollBottom = rows - 1;
        wrapPending  = false;

        // The cursor/region saved when the alternate screen was entered describe a screen of the
        // OLD size, and leaving it restores them. A program that is resized while it owns the
        // alternate screen (nmon redraws on SIGWINCH by leaving and re-entering it) would
        // otherwise hand back a stale margin: after growing 32 -> 51 rows, the exit restored
        // scroll region [0,31], pinning the prompt to row 31 with no scrollback. The live region
        // was just reset to the full screen above, so the saved one gets the same treatment.
        altSavedScrollTop    = 0;
        altSavedScrollBottom = rows - 1;
        altSavedRow          = Math.min(altSavedRow, rows - 1);
        altSavedCol          = Math.min(altSavedCol, cols - 1);

        // Keep whatever stops the program set for columns that still exist, and give brand-new
        // columns the default every-8 pattern rather than leaving them with no stops at all.
        boolean[] oldStops = tabStops;
        tabStops = new boolean[newCols];
        for (int c = 0; c < newCols; c++)
            tabStops[c] = c < oldStops.length ? oldStops[c] : (c % 8 == 0 && c > 0);
    }

    // -----------------------------------------------------------------------
    // Entry point
    // -----------------------------------------------------------------------
    public synchronized void processBytes(byte[] data, int offset, int length) {
        for (int i = offset; i < offset + length; i++) processByte(data[i] & 0xFF);
        notifyChange();
    }

    public synchronized void processBytes(byte[] data) { processBytes(data, 0, data.length); }

    // -----------------------------------------------------------------------
    // Byte-level processing
    // -----------------------------------------------------------------------
    private void processByte(int b) {
        // OSC/DCS/SOS/PM/APC string content is opaque bytes until its terminator (BEL, ST, or
        // ESC \) — it must never be run through UTF-8 decoding or C1 interpretation below. A
        // multi-byte character embedded in one of these strings (e.g. a spinner glyph in an
        // OSC "set window title" sequence) has a UTF-8 continuation byte that can itself fall
        // in the 0x80-0x9F C1 range; decoding it as a real character called processCodePoint(),
        // which WRITES to the visible screen and moves the cursor — corrupting on-screen
        // content with fragments of a title that was only ever supposed to be swallowed.
        if (state == State.OSC || state == State.OSC_ESC) { processOscByte(b); return; }

        if (utf8Remaining > 0) {
            if ((b & 0xC0) == 0x80) {
                utf8Codepoint = (utf8Codepoint << 6) | (b & 0x3F);
                if (--utf8Remaining == 0) processCodePoint(utf8Codepoint);
                return;
            }
            utf8Remaining = 0; // invalid — discard
        }
        // C1 controls (0x80-0x9F): 8-bit equivalents of ESC + letter.
        // These overlap the UTF-8 continuation-byte range, so handle them before UTF-8.
        if (b >= 0x80 && b <= 0x9F) { processC1(b); return; }
        if      ((b & 0x80) == 0) processASCII(b);
        else if ((b & 0xE0) == 0xC0) { utf8Codepoint = b & 0x1F; utf8Remaining = 1; }
        else if ((b & 0xF0) == 0xE0) { utf8Codepoint = b & 0x0F; utf8Remaining = 2; }
        else if ((b & 0xF8) == 0xF0) { utf8Codepoint = b & 0x07; utf8Remaining = 3; }
    }

    /** Buffers one raw byte of an OSC/DCS/SOS/PM/APC string, recognizing only its terminators
     *  (BEL or ESC \) — see the caller for why this must run before any UTF-8/C1 interpretation.
     *  Deliberately does NOT treat the raw 8-bit ST byte (0x9C) as a terminator here: 0x9C is
     *  also a valid UTF-8 continuation byte (10011100, inside the 0x80-0xBF range), so any
     *  multi-byte character embedded in the string — e.g. a spinner glyph — whose 2nd or 3rd
     *  byte happens to equal 0x9C would otherwise end the OSC mid-string. Everything after that
     *  false terminator would then be parsed as normal text and printed straight onto the
     *  screen at the cursor's position (a real, reproduced bug: an OSC 0 title containing "✳ "
     *  before its text leaked "Ativar auto mode permanentemente no Claude Code" onto the grid).
     *  BEL (0x07) and ESC (0x1B) are both below 0x80 and can never appear as a UTF-8 continuation
     *  byte, so they remain unambiguous terminators. */
    private void processOscByte(int b) {
        if (state == State.OSC_ESC) {
            if (b == '\\') { oscEndedByBel = false; finishOsc(); }
            else           { state = State.OSC; appendOsc(b); }
            return;
        }
        if      (b == 0x1B) state = State.OSC_ESC;
        else if (b == 0x07) { oscEndedByBel = true; finishOsc(); }
        else appendOsc(b);
    }

    private void appendOsc(int b) {
        if (oscBuffer.length() < MAX_OSC_LEN) oscBuffer.append((char) b);
        else oscOverflow = true;
    }

    /** Called on every OSC terminator (BEL, ST, or ESC \). Extracts the title text from a
     *  "set window/icon title" sequence (Ps 0, 1, or 2 — see ECMA-48 / XTerm ctlseqs) and hands
     *  it to the title listener; any other OSC (color queries, hyperlinks, clipboard, etc.) is
     *  still just swallowed, same as before. */
    private void finishOsc() {
        state = State.NORMAL;
        String raw = oscBuffer.toString();
        oscBuffer.setLength(0);
        int intro = stringIntro;
        stringIntro = 0;
        if (intro == ']' && handleOsc(raw)) return;
        reportIgnoredString(intro, raw);
    }

    /** Acts on the OSC strings the emulator understands; false for any other (it gets reported). */
    private boolean handleOsc(String raw) {
        int sep = raw.indexOf(';');
        if (sep <= 0) return false;
        String ps = raw.substring(0, sep);
        String pt = raw.substring(sep + 1);
        switch (ps) {
            case "0", "2" -> {
                // oscBuffer holds one raw byte per char (0-255), never UTF-8-decoded — harmless
                // while this buffer was only ever discarded, but the title text can contain
                // accented characters or icon glyphs, so decode it properly before surfacing it.
                byte[] bytes = new byte[pt.length()];
                for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) pt.charAt(i);
                setTitle(new String(bytes, StandardCharsets.UTF_8));
                return true;
            }
            case "10", "11", "12" -> {
                // Colour queries ("?") — programs ask for the background to pick a light or dark
                // theme (vim, bat, delta…) and wait for an answer until a timeout. Setting these
                // colours from the remote side is not supported.
                if (!pt.equals("?")) return false;
                int rgb = ps.equals("11") ? reportBgRgb : reportFgRgb;   // 12 = cursor: drawn in fg
                send("\033]" + ps + ";" + xparseColor(rgb) + oscTerminator());
                return true;
            }
            case "4" -> {
                // Palette queries, possibly several: "4;1;?;9;?". Setting the palette is not
                // supported, so anything but a pure query is left to be reported.
                String[] parts = pt.split(";", -1);
                if (parts.length == 0 || parts.length % 2 != 0) return false;
                for (int i = 0; i < parts.length; i += 2) {
                    if (!parts[i + 1].equals("?") || !isSmallInt(parts[i], 255)) return false;
                }
                for (int i = 0; i < parts.length; i += 2) {
                    int idx = Integer.parseInt(parts[i]);
                    send("\033]4;" + idx + ";" + xparseColor(PALETTE[idx]) + oscTerminator());
                }
                return true;
            }
            case "52" -> { return handleClipboardWrite(pt); }
            default -> { return false; }
        }
    }

    /**
     * OSC 52 ; Pc ; Pd — put base64 {@code Pd} on the clipboard (tmux, vim and neovim use it to
     * copy over SSH). Write-only by design: the "?" query, which would hand the local clipboard
     * to the remote side, is never answered. A payload cut short by MAX_OSC_LEN, or that is not
     * valid base64, is ignored rather than copied half-way. Which selection Pc names doesn't
     * matter here — Windows has just the one clipboard.
     */
    private boolean handleClipboardWrite(String pt) {
        int sep = pt.indexOf(';');
        if (sep < 0) return false;
        String data = pt.substring(sep + 1);
        if (!allowClipboardWrite || data.equals("?") || oscOverflow || clipboardListener == null) return false;
        byte[] decoded;
        try {
            decoded = java.util.Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException notBase64) {
            return false;
        }
        clipboardListener.onClipboardWrite(new String(decoded, StandardCharsets.UTF_8));
        return true;
    }

    private void setTitle(String title) {
        currentTitle = title;
        if (titleListener != null) titleListener.onTitleChanged(title);
    }

    private String oscTerminator() { return oscEndedByBel ? "\007" : "\033\\"; }

    /** 0xRRGGBB as X11's "rgb:RRRR/GGGG/BBBB" — the format xterm answers colour queries in. */
    private static String xparseColor(int rgb) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        return String.format("rgb:%02x%02x/%02x%02x/%02x%02x", r, r, g, g, b, b);
    }

    private static boolean isSmallInt(String s, int max) {
        if (s.isEmpty() || s.length() > 3) return false;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        return Integer.parseInt(s) <= max;
    }

    private void processC1(int b) {
        switch (b) {
            case 0x84 -> ind();
            case 0x85 -> nel();
            case 0x8D -> ri();
            case 0x9B -> beginCsi();
            case 0x9C -> { oscEndedByBel = false; finishOsc(); }  // ST — terminates any open string
            case 0x90 -> beginString('P');   // DCS
            case 0x98 -> beginString('X');   // SOS
            case 0x9D -> beginString(']');   // OSC
            case 0x9E -> beginString('^');   // PM
            case 0x9F -> beginString('_');   // APC
            default -> unhandled(String.format("C1 0x%02X", b));
        }
    }

    private void beginCsi() {
        state = State.CSI;
        params.clear();
        csiPrivate      = false;
        csiIntermediate = false;
        csiPrefix       = 0;
        csiInterBytes.setLength(0);
        csiSubs.clear();
        csiInSub        = false;
    }

    private void beginString(int introducer) {
        state = State.OSC;
        oscBuffer.setLength(0);
        oscOverflow = false;
        stringIntro = introducer;
    }

    // -----------------------------------------------------------------------
    // Unhandled-sequence reporting
    // -----------------------------------------------------------------------
    private void unhandled(String key) { unhandled(key, null); }

    /** Reports a sequence that was received and ignored — once per distinct {@code key}, up to
     *  {@link #MAX_UNHANDLED_KEYS}. {@code detail} is appended to the first report only. */
    private void unhandled(String key, String detail) {
        if (unhandledListener == null) return;
        if (reportedUnhandled.contains(key)) return;
        if (reportedUnhandled.size() >= MAX_UNHANDLED_KEYS) {
            if (!unhandledCapped) {
                unhandledCapped = true;
                unhandledListener.onUnhandled("unhandled-sequence log limit (" + MAX_UNHANDLED_KEYS
                    + ") reached; further distinct sequences are not logged");
            }
            return;
        }
        reportedUnhandled.add(key);
        unhandledListener.onUnhandled("unhandled: " + key + (detail == null ? "" : " (" + detail + ")"));
    }

    /** Printable ASCII as is, anything else as 0xNN — the log must never carry a raw control byte. */
    private static String printable(int b) {
        return (b >= 0x20 && b < 0x7F) ? String.valueOf((char) b) : String.format("0x%02X", b);
    }

    /** Full text of the CSI sequence being dispatched: prefix, parameters, intermediates, final. */
    private String csiKey(int finalByte) {
        StringBuilder sb = new StringBuilder("CSI");
        if (csiPrefix != 0) sb.append(' ').append((char) csiPrefix);
        if (!params.isEmpty()) {
            sb.append(' ');
            for (int i = 0; i < params.size(); i++) {
                if (i > 0) sb.append(';');
                sb.append(params.get(i));
                List<Integer> subs = csiSubs.get(i);
                if (subs != null) for (int s : subs) sb.append(':').append(s);
            }
        }
        // An intermediate space (DECSCUSR is "CSI Ps SP q") would vanish in a log line — spell it.
        if (csiInterBytes.length() > 0) sb.append(' ').append(csiInterBytes.toString().replace(" ", "SP"));
        return sb.append(' ').append(printable(finalByte)).toString();
    }

    /** OSC is acted on only for Ps 0 and 2 (the window title); every other OSC, and every
     *  DCS/APC/PM/SOS, is swallowed. Report the kind and the length — never the payload, which
     *  can be a title, a URL or clipboard data. */
    private void reportIgnoredString(int intro, String raw) {
        if (intro == 0 || unhandledListener == null) return;
        if (intro == ']') {
            int n = 0;
            while (n < raw.length() && n < 6 && raw.charAt(n) >= '0' && raw.charAt(n) <= '9') n++;
            String ps = raw.substring(0, n);
            if (ps.equals("0") || ps.equals("2")) return;
            unhandled("OSC " + (ps.isEmpty() ? "(no number)" : ps), raw.length() + " bytes");
            return;
        }
        String name = switch (intro) {
            case 'P' -> "DCS";
            case '_' -> "APC";
            case '^' -> "PM";
            case 'X' -> "SOS";
            case 'k' -> "ESC k (title string)";
            default  -> "string " + printable(intro);
        };
        unhandled(name, raw.length() + " bytes");
    }

    /** Executes a C0 control character. Kept separate from the parser state machine because
     *  these fire both in normal text and from inside an unfinished escape sequence. */
    private void executeC0(int b) {
        switch (b) {
            case 0x07 -> {}                                              // BEL
            case 0x08 -> { if (cursorCol > 0) { cursorCol--; wrapPending = false; } }
            case 0x09 -> advanceTab();
            case 0x0A, 0x0B, 0x0C -> {
                lineFeed();
                if (implicitCrOnLf) { cursorCol = 0; wrapPending = false; }
            }
            case 0x0D -> { cursorCol = 0; wrapPending = false; }
            case 0x0E -> useG1 = true;
            case 0x0F -> useG1 = false;
            default   -> {}
        }
    }

    private void processASCII(int b) {
        // DEL is ignored everywhere — in text and inside a sequence alike (ECMA-48, and what xterm
        // does). Treating it as a printable character wrote a cell and moved the cursor.
        if (b == 0x7F) return;
        // ESC always (re)starts an escape sequence, regardless of current parser state.
        // CAN (0x18) and SUB (0x1A) also cancel the current sequence.
        if (b == 0x1B) { state = State.ESC; return; }
        if (b == 0x18 || b == 0x1A) { state = State.NORMAL; return; }

        // A C0 control arriving part-way through an escape/control sequence is executed straight
        // away and the sequence carries on parsing where it left off (ECMA-48 §5.3) — only ESC,
        // CAN and SUB, handled above, may interrupt one. Letting it fall through to the CSI
        // parser instead would abandon the sequence, and its remaining bytes would then be
        // printed as text: "ESC [ 2 C" with a control spliced in showed up on screen as "2C".
        // OSC/DCS string content never reaches here — processByte diverts it first — so BEL
        // still terminates a title as it should.
        if (b < 0x20 && state != State.NORMAL) { executeC0(b); return; }

        if (state == State.NORMAL) {
            if (b < 0x20) executeC0(b);
            else          processCodePoint(b);
        } else if (state == State.ESC) {
            processEscape(b);
        } else if (state == State.ESC_INTER) {
            // More intermediates may follow (e.g. "ESC ( % 5"); the first byte from 0x30 up is
            // the final one and completes the sequence.
            if (b >= 0x20 && b <= 0x2F) {
                if (escInterBytes.length() < 4) escInterBytes.append((char) b);
                return;
            }
            state = State.NORMAL;
            dispatchEscIntermediate(b);
        } else if (state == State.CSI) {
            processCSI(b);
        }
    }

    /**
     * An escape sequence of the form ESC, one or more intermediate bytes (0x20-0x2F), final byte.
     * Handled as one class rather than one intermediate at a time: the parser used to know only
     * '(' ')' and '#', so any other intermediate dropped straight back to text and the final byte
     * was printed — "ESC % G" showed up on screen as a stray "G".
     */
    private void dispatchEscIntermediate(int finalByte) {
        String inter = escInterBytes.toString();
        char first = inter.charAt(0);
        boolean single = inter.length() == 1;

        if (first == '(' || first == ')') {
            // G0/G1 designation. Only DEC Special Graphics ("0") differs from ASCII here; any
            // other set — including multi-byte designators like "( % 5" — is treated as ASCII.
            boolean lineDrawing = single && finalByte == '0';
            if (first == '(') g0LineDrawing = lineDrawing; else g1LineDrawing = lineDrawing;
            if (single && (finalByte == '0' || finalByte == 'B')) return;
        } else if (single && first == '#' && finalByte == '8') {
            decaln();
            return;
        } else if (single && first == '%' && finalByte == 'G') {
            return;   // select UTF-8: already the only encoding we decode
        } else if (single && first == ' ' && finalByte == 'F') {
            return;   // S7C1T: our responses are 7-bit already
        }
        // Everything else is consumed (never printed) and reported: ESC # 3-6 (double-size
        // lines), ESC % @, ESC SP G (8-bit responses), ESC * + - . / (G2/G3 sets, unsupported).
        if (unhandledListener != null)
            unhandled("ESC " + inter.replace(" ", "SP") + " " + printable(finalByte));
    }

    private void processCodePoint(int cp) {
        // Reject what the incremental UTF-8 decoder can produce from malformed input: values
        // past the Unicode maximum, and lone surrogates (never valid as UTF-8). Storing either
        // would make Character.toChars() throw on the render thread — i.e. a malformed or
        // hostile byte stream could kill the terminal tab.
        if (cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) return;

        boolean lineDrawing = (useG1 ? g1LineDrawing : g0LineDrawing) && cp >= 0x60 && cp <= 0x7E;
        // Stored as a code point, so characters outside the BMP survive instead of becoming '?'.
        int ch = lineDrawing ? ACS_MAP[cp - 0x60] : cp;

        // A double-width glyph occupies two columns. The remote side counts it as two when
        // positioning the cursor, so we must too — otherwise every wide character (CJK, emoji,
        // the box-drawing/status glyphs modern CLIs use) shifts our idea of the cursor column
        // one further left than the server's, and subsequent ESC[K / cursor addressing lands in
        // the wrong place, leaving stale text on screen. Line-drawing ACS output is always
        // single-width regardless of the mapped glyph.
        int width = lineDrawing ? 1 : charWidth(cp);
        // Zero-width (combining marks, variation selectors, ZWJ): consume no column and leave
        // the previously written cell alone. Rendering the mark itself would need per-cell
        // grapheme clusters, which this one-code-point-per-cell model doesn't have — but silently
        // dropping it keeps the cursor in sync, which is what matters for screen correctness.
        if (width == 0) return;

        if (wrapPending) {
            wrapPending = false;
            cursorCol   = 0;
            advanceLine();
        }
        // A wide glyph that no longer fits in the current line wraps whole, rather than being
        // split across the boundary — but only when wrapping is allowed at all.
        if (autoWrap && width == 2 && cursorCol == cols - 1) {
            eraseCell(activeBuffer[cursorRow][cursorCol]);
            cursorCol = 0;
            advanceLine();
        }

        // IRM: open a gap of the glyph's width at the cursor first; what falls off the right
        // margin is lost, exactly as with ICH.
        if (insertMode) insertChars(width);

        writeCell(cursorRow, cursorCol, ch);
        if (width == 2) {
            writeCell(cursorRow, cursorCol + 1, ' ');
            if (cursorCol + 1 < cols) activeBuffer[cursorRow][cursorCol + 1].wideTrailer = true;
        }

        if (cursorCol + width <= cols - 1) cursorCol += width;
        // With DECAWM off the cursor stays put at the right margin and further writes overwrite
        // that last column, instead of continuing on the next line.
        else if (autoWrap) wrapPending = true;

        lastPrintedCp = cp;
    }

    /**
     * REP (CSI n b): repeat the preceding graphic character n times. ncurses relies on it with
     * {@code TERM=xterm-256color} (terminfo {@code rep}) to draw long runs — nmon's horizontal
     * rules, frame lines and load bars — instead of sending every character. Dropping it leaves
     * only the first character of each run on screen.
     *
     * <p>n comes from the remote side, so it is capped at one full screen: anything past that
     * only rewrites cells that are already overwritten, and an unbounded count (ESC[999999999b)
     * would otherwise stall the parser thread.
     */
    private void repeatLastChar(int n) {
        if (lastPrintedCp < 0) return;
        int count = Math.min(Math.max(1, n), cols * rows);
        // Each repeat goes through processCodePoint, so wrap, double-width glyphs and the
        // current line-drawing charset all behave exactly as if the character had been resent.
        int cp = lastPrintedCp;
        for (int i = 0; i < count; i++) processCodePoint(cp);
    }

    /**
     * Columns occupied by a code point: 2 for East Asian Wide/Fullwidth characters and emoji,
     * 0 for combining marks, 1 otherwise. This is the {@code wcwidth} behaviour every terminal
     * and every well-behaved remote program assumes, so it must match theirs for cursor
     * positioning to stay in sync.
     */
    public static int charWidth(int cp) {
        // Combining marks / zero-width — attach to the previous cell, consume no column.
        if (cp == 0x200B || cp == 0xFEFF
            || (cp >= 0x0300 && cp <= 0x036F)   // combining diacritical marks
            || (cp >= 0x200C && cp <= 0x200F)   // ZWNJ/ZWJ, LRM/RLM
            || (cp >= 0xFE00 && cp <= 0xFE0F))  // variation selectors
            return 0;

        if (cp < 0x1100) return 1;              // fast path: Latin/Greek/Cyrillic/etc.

        if ((cp >= 0x1100 && cp <= 0x115F)      // Hangul Jamo initial consonants
            || (cp >= 0x2E80 && cp <= 0x303E)   // CJK radicals, Kangxi, CJK symbols
            || (cp >= 0x3041 && cp <= 0x33FF)   // Hiragana, Katakana, Hangul Compat, CJK compat
            || (cp >= 0x3400 && cp <= 0x4DBF)   // CJK Unified Ext A
            || (cp >= 0x4E00 && cp <= 0x9FFF)   // CJK Unified Ideographs
            || (cp >= 0xA000 && cp <= 0xA4CF)   // Yi
            || (cp >= 0xAC00 && cp <= 0xD7A3)   // Hangul syllables
            || (cp >= 0xF900 && cp <= 0xFAFF)   // CJK compatibility ideographs
            || (cp >= 0xFE10 && cp <= 0xFE19)   // vertical forms
            || (cp >= 0xFE30 && cp <= 0xFE6F)   // CJK compatibility forms
            || (cp >= 0xFF00 && cp <= 0xFF60)   // fullwidth forms
            || (cp >= 0xFFE0 && cp <= 0xFFE6))  // fullwidth signs
            return 2;

        // Emoji and pictographs (the ranges modern CLIs use for status indicators).
        if ((cp >= 0x1F300 && cp <= 0x1F64F)
            || (cp >= 0x1F680 && cp <= 0x1F6FF)
            || (cp >= 0x1F900 && cp <= 0x1F9FF)
            || (cp >= 0x1FA70 && cp <= 0x1FAFF)
            || (cp >= 0x20000 && cp <= 0x3FFFD)) // CJK Unified Ext B-F
            return 2;

        return 1;
    }

    private void processEscape(int b) {
        // ESC followed by an intermediate byte: the sequence isn't complete until its final byte.
        // Covers charset designation "( )", "#" line attributes, "%", " " and the G2/G3
        // designators — see dispatchEscIntermediate.
        if (b >= 0x20 && b <= 0x2F) {
            escInterBytes.setLength(0);
            escInterBytes.append((char) b);
            state = State.ESC_INTER;
            return;
        }
        state = State.NORMAL;
        switch (b) {
            case '[' -> beginCsi();
            case ']' -> beginString(']');
            // String sequences — consume until ST (ESC \) using the OSC state machine
            case 'P', '_', '^', 'X', 'k' -> beginString(b);
            case '7' -> saveCursor();
            case '8' -> restoreCursor();
            case 'c' -> ris();
            case 'H' -> hts();          // set tab stop at the cursor column
            case 'D' -> ind();
            case 'E' -> nel();
            case 'M' -> ri();
            // A stray ST (ESC \) outside any string is harmless noise, not a missing feature.
            case '\\' -> {}
            default -> { if (unhandledListener != null) unhandled("ESC " + printable(b)); }
        }
    }

    private void processCSI(int b) {
        // Private-mode prefix characters (must come before digits)
        if (b == '?' || b == '>' || b == '<' || b == '=') {
            csiPrivate = true;
            if (csiPrefix == 0) csiPrefix = b;
            return;
        }
        // Intermediate bytes (SP ! " # $ % & ' ( ) * + , - . /)
        // These are part of the sequence — buffer them, don't exit CSI
        if (b >= 0x20 && b <= 0x2F) {
            csiIntermediate = true;
            if (csiInterBytes.length() < 4) csiInterBytes.append((char) b);
            return;
        }
        if (b >= '0' && b <= '9') {
            if (params.isEmpty()) params.add(0);
            int idx = params.size() - 1;
            if (csiInSub) {
                List<Integer> subs = csiSubs.get(idx);
                int last = subs.size() - 1;
                subs.set(last, (int) Math.min((long) subs.get(last) * 10 + (b - '0'), MAX_CSI_PARAM_VALUE));
                return;
            }
            // Clamp accumulation so a long digit run can't overflow int into a negative value.
            params.set(idx, (int) Math.min((long) params.get(idx) * 10 + (b - '0'), MAX_CSI_PARAM_VALUE));
            return;
        }
        // ':' opens a sub-parameter of the current parameter ("ESC[4:3m", "ESC[38:2::R:G:Bm").
        // It used to be taken for the final byte: the sequence ended there and the rest of it
        // ("3m") was printed as text. An omitted sub-parameter stands for 0, like a parameter.
        if (b == ':') {
            if (params.isEmpty()) params.add(0);
            List<Integer> subs = csiSubs.computeIfAbsent(params.size() - 1, k -> new ArrayList<>());
            if (subs.size() < MAX_CSI_SUBPARAMS) subs.add(0);
            csiInSub = true;
            return;
        }
        // ';' ends the current parameter and opens the next. Arriving with nothing accumulated
        // means the parameter it ends was omitted, which stands for 0 — record that before
        // opening the next one. Without it "ESC[;7m" collapsed to a single parameter 7: the
        // leading reset was lost, so SGR attributes accumulated across sequences instead of
        // being cleared (vttest's rendition table ended up with blink and underline bleeding
        // into the "reversed" column), and "ESC[;5H" addressed row 5 instead of row 1 column 5.
        //
        // The cap stops a hostile server streaming endless ';' from growing the list without
        // bound (which would exhaust the heap). Real terminals ignore excess parameters, so
        // dropping them past the cap is spec-compatible.
        if (b == ';') {
            if (params.isEmpty()) params.add(0);
            if (params.size() < MAX_CSI_PARAMS) params.add(0);
            csiInSub = false;
            return;
        }

        state = State.NORMAL;

        // Sequences with intermediate bytes (e.g. DECSCUSR \e[N SP q) — none are implemented
        if (csiIntermediate) {
            csiIntermediate = false;
            if (b == 'p' && csiInterBytes.toString().equals("$")) { answerModeQuery(); return; }
            if (unhandledListener != null) unhandled(csiKey(b));
            return;
        }

        // Sub-parameters are only understood in SGR. Anywhere else, acting on the main values
        // alone could do the wrong thing, so the whole sequence is dropped (and reported).
        if (!csiSubs.isEmpty() && (csiPrivate || b != 'm')) {
            if (unhandledListener != null) unhandled(csiKey(b));
            return;
        }

        if (csiPrivate) { processCSIPrivate(b); return; }

        int p1 = params.isEmpty()       ? 0 : params.get(0);
        int p2 = params.size() < 2      ? 0 : params.get(1);

        switch ((char) b) {
            case 'A' -> moveCursorInRegion(cursorRow - Math.max(1, p1), cursorCol);
            case 'B' -> moveCursorInRegion(cursorRow + Math.max(1, p1), cursorCol);
            case 'C' -> moveCursor(cursorRow, cursorCol + Math.max(1, p1));
            case 'D' -> moveCursor(cursorRow, cursorCol - Math.max(1, p1));
            case 'E' -> moveCursor(cursorRow + Math.max(1, p1), 0);
            case 'F' -> moveCursor(cursorRow - Math.max(1, p1), 0);
            case 'G' -> moveCursor(cursorRow, Math.max(1, p1) - 1);
            case 'H', 'f' -> cup(Math.max(1, p1) - 1, Math.max(1, p2) - 1);
            case 'J' -> eraseDisplay(p1);
            case 'K' -> eraseLine(p1);
            case 'L' -> insertLines(Math.max(1, p1));
            case 'M' -> deleteLines(Math.max(1, p1));
            case 'P' -> deleteChars(Math.max(1, p1));
            case 'X' -> eraseChars(Math.max(1, p1));
            case '@' -> insertChars(Math.max(1, p1));
            case 'S' -> scrollUp(Math.max(1, p1));
            case 'T' -> scrollDown(Math.max(1, p1));
            case 'b' -> repeatLastChar(p1);
            case 'd' -> moveCursor(Math.max(1, p1) - 1, cursorCol);
            case 'g' -> tbc(p1);
            case 'm' -> processSGR();
            case 'n' -> processDSR(p1);
            case 'r' -> decstbm();
            case 's' -> saveCursor();
            case 'u' -> restoreCursor();
            case 'c' -> sendDA();
            case 't' -> processXtwinops(p1);
            case 'I' -> forwardTabs(Math.max(1, p1));
            case 'Z' -> backTabs(Math.max(1, p1));
            case 'h' -> setAnsiModes(true);
            case 'l' -> setAnsiModes(false);
            default  -> { if (unhandledListener != null) unhandled(csiKey(b)); }
        }
    }

    private void processCSIPrivate(int b) {
        if (csiPrefix == '?' && (b == 'h' || b == 'l')) {
            // DECSET/DECRST take any number of modes ("CSI ? 1000 ; 1006 h", "CSI ? 12 ; 25 h"),
            // applied left to right. Only the first used to be acted on, so the rest were lost —
            // cvvis ("?12;25h") never showed the cursor, rs2 ("?3;4l") never left 132 columns.
            boolean on = b == 'h';
            if (params.isEmpty()) params.add(0);
            for (int mode : params) {
                if (!setPrivateMode(mode, on) && unhandledListener != null)
                    unhandled("CSI ? " + mode + " " + (char) b);
            }
            return;
        }
        int p1 = params.isEmpty() ? 0 : params.get(0);
        if (csiPrefix == '>' && b == 'c' && p1 == 0) {
            // Secondary DA. Answer as a VT220 (Pp=1), firmware 1.0 — deliberately not claiming to
            // be xterm, which would invite xterm-only follow-up queries.
            send("\033[>1;10;0c");
            return;
        }
        if (csiPrefix == '>' && b == 'q' && p1 == 0) {
            // XTVERSION: name and version, as a DCS string.
            send("\033P>|Capoeira SSH " + br.com.capoeirassh.ssh.BuildInfo.VERSION + "\033\\");
            return;
        }
        if (csiPrefix == '?' && b == 'n' && p1 == 6) {
            // DECXCPR: cursor position, private form of DSR 6.
            send("\033[?" + (cursorRow + 1) + ";" + (cursorCol + 1) + "R");
            return;
        }
        // e.g. CSI ? u (kitty keyboard query: no reply is the documented "unsupported" answer)
        if (unhandledListener != null) unhandled(csiKey(b));
    }

    /**
     * DECRQM ("CSI ? Ps $ p" / "CSI Ps $ p"): report whether a mode is set. Programs probe modes
     * this way before relying on them (synchronized output, bracketed paste…) and otherwise wait
     * for a timeout. Answer codes: 0 not recognized, 1 set, 2 reset, 3 permanently set,
     * 4 permanently reset.
     */
    private void answerModeQuery() {
        int mode = params.isEmpty() ? 0 : params.get(0);
        boolean dec = csiPrefix == '?';
        int v = dec ? privateModeState(mode) : ansiModeState(mode);
        send("\033[" + (dec ? "?" : "") + mode + ";" + v + "$y");
    }

    private int privateModeState(int mode) {
        return switch (mode) {
            case 1                -> appCursorKeys  ? 1 : 2;
            case 3                -> cols == 132    ? 1 : 2;
            case 6                -> originMode     ? 1 : 2;
            case 7                -> autoWrap       ? 1 : 2;
            case 25               -> cursorVisible  ? 1 : 2;
            case 47, 1047, 1049   -> altBufferActive ? 1 : 2;
            case 2004             -> bracketedPaste ? 1 : 2;
            case 9, 1000, 1002, 1003 -> mouseMode == mode ? 1 : 2;
            case 1005, 1006, 1015 -> mouseEncoding == mode ? 1 : 2;
            case 1004             -> focusEvents ? 1 : 2;
            case 1007             -> altScroll   ? 1 : 2;
            case 4                -> 4;   // smooth scroll: never
            case 12               -> 3;   // cursor blink: always
            default               -> 0;   // synchronized output and anything else: not implemented
        };
    }

    private int ansiModeState(int mode) {
        return switch (mode) {
            case 4  -> insertMode ? 1 : 2;
            case 20 -> 4;                 // LNM: never
            default -> 0;
        };
    }

    /** Applies one DEC private mode; false when the mode is not implemented. */
    private boolean setPrivateMode(int mode, boolean on) {
        switch (mode) {
            case 1           -> appCursorKeys = on;
            case 3           -> deccolm(on);     // 132 / 80-column mode
            case 6           -> decom(on);       // origin mode
            case 7           -> { autoWrap = on; if (!on) wrapPending = false; }  // DECAWM
            case 4, 12       -> {} // smooth scroll / cursor blink — cosmetic, deliberately ignored
            case 25          -> cursorVisible = on;
            case 47, 1047    -> { if (on) activateAltBuffer(true); else deactivateAltBuffer(true); }
            case 1049        -> { if (on) activateAltBuffer(true); else exitAltScreen1049(); }
            case 2004        -> bracketedPaste = on;
            // Which mouse events to report. Setting one replaces the others; resetting the
            // active one turns reporting off.
            case 9, 1000, 1002, 1003 -> { if (on) mouseMode = mode; else if (mouseMode == mode) mouseMode = 0; }
            // How to encode them (UTF-8, SGR, urxvt); off = the legacy one-byte encoding.
            case 1005, 1006, 1015    -> { if (on) mouseEncoding = mode; else if (mouseEncoding == mode) mouseEncoding = 0; }
            case 1004        -> focusEvents = on;
            case 1007        -> altScroll = on;
            default          -> { return false; }
        }
        return true;
    }

    // -----------------------------------------------------------------------
    // VT sequences
    // -----------------------------------------------------------------------
    private void ind() {
        if (cursorRow == scrollBottom) scrollRegion(1);
        else moveCursor(cursorRow + 1, cursorCol);
    }

    private void nel() { cursorCol = 0; ind(); }

    private void ri() {
        if (cursorRow == scrollTop) scrollRegion(-1);
        else moveCursor(cursorRow - 1, cursorCol);
    }

    private void ris() {
        for (TerminalCell[] row : primaryBuffer)   for (TerminalCell c : row) c.clear();
        for (TerminalCell[] row : alternateBuffer) for (TerminalCell c : row) c.clear();
        scrollback.clear();
        if (altBufferActive) { altBufferActive = false; activeBuffer = primaryBuffer; }
        resetState();
    }

    /**
     * DECALN (ESC # 8) — Screen Alignment Pattern: fills the whole visible screen with 'E',
     * resets the scrolling region to the full screen, and homes the cursor. A DEC diagnostic
     * for checking screen alignment, but terminal test suites lean on it as a bulk "paint every
     * cell" primitive — vttest fills the screen with E and then carves the pattern it wants back
     * out with erase operations, so a no-op here doesn't just lose the E's, it also leaves
     * whatever was on screen before showing through wherever the test doesn't draw.
     * Fills with default attributes (not the current SGR), matching xterm.
     */
    private void decaln() {
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                TerminalCell cell = activeBuffer[r][c];
                cell.clear();
                cell.character = 'E';
            }
        }
        scrollTop    = 0;
        scrollBottom = rows - 1;
        cursorRow    = 0;
        cursorCol    = 0;
        wrapPending  = false;
    }

    /**
     * DECCOLM (ESC[?3h / ESC[?3l) — switch between 132- and 80-column mode. On a real VT100 this
     * changed the hardware column count; here it has to resize the window, so it is gated behind
     * a per-session option (see {@link #setAllowColumnMode}) and simply ignored when off, which
     * is how xterm treats it by default too.
     *
     * The buffer is resized SYNCHRONOUSLY here rather than waiting for the window resize to come
     * back round: a program that sends DECCOLM starts drawing at the new width immediately, and
     * the window resize is asynchronous (and debounced), so deferring would send that first
     * screenful into a buffer still at the old width and wrap it.
     *
     * Per DEC STD 070 the mode change also clears the screen, homes the cursor and resets the
     * scrolling region — programs rely on that instead of sending a separate clear.
     */
    private void deccolm(boolean wide) {
        if (!allowColumnMode) return;
        int target = wide ? 132 : 80;
        resize(target, rows);
        for (TerminalCell[] row : activeBuffer) for (TerminalCell c : row) c.clear();
        cursorRow    = 0;
        cursorCol    = 0;
        wrapPending  = false;
        scrollTop    = 0;
        scrollBottom = rows - 1;
        if (columnModeListener != null) columnModeListener.onColumnModeChanged(target);
    }

    /**
     * DECOM (ESC[?6h / ESC[?6l) — origin mode. Switching it either way homes the cursor, and
     * "home" itself depends on the mode: the top margin of the scrolling region when set, the
     * top of the screen when reset.
     */
    private void decom(boolean on) {
        originMode = on;
        cursorRow   = on ? scrollTop : 0;
        cursorCol   = 0;
        wrapPending = false;
    }

    private void decstbm() {
        int top = params.isEmpty()       ? 1     : params.get(0);
        int bot = params.size() < 2      ? rows  : params.get(1);
        scrollTop    = Math.max(0, top - 1);
        scrollBottom = Math.min(rows - 1, bot - 1);
        if (scrollTop >= scrollBottom) { scrollTop = 0; scrollBottom = rows - 1; }
        // DECSTBM homes the cursor; in origin mode home is the region's top margin.
        cursorRow   = originMode ? scrollTop : 0;
        cursorCol   = 0;
        wrapPending = false;
    }

    private void eraseDisplay(int mode) {
        switch (mode) {
            case 0 -> {
                clearLineRange(cursorRow, cursorCol, cols);
                for (int r = cursorRow + 1; r < rows; r++) clearLineRange(r, 0, cols);
            }
            case 1 -> {
                for (int r = 0; r < cursorRow; r++) clearLineRange(r, 0, cols);
                clearLineRange(cursorRow, 0, cursorCol + 1);
            }
            case 2 -> { for (int r = 0; r < rows; r++) clearLineRange(r, 0, cols); }
            case 3 -> { for (int r = 0; r < rows; r++) clearLineRange(r, 0, cols); scrollback.clear(); }
        }
    }

    private void eraseLine(int mode) {
        switch (mode) {
            case 0 -> clearLineRange(cursorRow, cursorCol, cols);
            case 1 -> clearLineRange(cursorRow, 0, cursorCol + 1);
            case 2 -> clearLineRange(cursorRow, 0, cols);
        }
    }

    private void insertLines(int n) {
        // Beyond this many repeats, [cursorRow, scrollBottom] is already fully
        // cleared and further iterations are no-ops — clamping avoids an
        // attacker-supplied repeat count (up to ~2^31) spinning the parser
        // thread (and, via the shared lock, the UI thread) for a long time.
        n = Math.min(n, scrollBottom - cursorRow + 1);
        for (int i = 0; i < n; i++) {
            for (int r = scrollBottom; r > cursorRow; r--)
                for (int c = 0; c < cols; c++) activeBuffer[r][c].copyFrom(activeBuffer[r - 1][c]);
            clearLineRange(cursorRow, 0, cols);
        }
    }

    private void deleteLines(int n) {
        // See insertLines() — same clamp rationale, mirrored for the delete direction.
        n = Math.min(n, scrollBottom - cursorRow + 1);
        for (int i = 0; i < n; i++) {
            for (int r = cursorRow; r < scrollBottom; r++)
                for (int c = 0; c < cols; c++) activeBuffer[r][c].copyFrom(activeBuffer[r + 1][c]);
            clearLineRange(scrollBottom, 0, cols);
        }
    }

    private void deleteChars(int n) {
        // Clamp to the remainder of the line — a remote-supplied count larger than
        // (cols - cursorCol) would otherwise drive `cols - n` negative below and
        // throw ArrayIndexOutOfBoundsException, killing the session.
        n = Math.min(n, cols - cursorCol);
        if (n <= 0) return;
        // Must use copyFrom (deep copy), not System.arraycopy (shallow reference copy).
        // arraycopy aliases cell objects, causing later writes to one cell to corrupt others.
        for (int c = cursorCol; c < cols - n; c++)
            activeBuffer[cursorRow][c].copyFrom(activeBuffer[cursorRow][c + n]);
        for (int c = cols - n; c < cols; c++) eraseCell(activeBuffer[cursorRow][c]);
    }

    private void eraseChars(int n) {
        for (int c = cursorCol; c < cursorCol + n && c < cols; c++)
            eraseCell(activeBuffer[cursorRow][c]);
    }

    private void insertChars(int n) {
        // Clamp to the remainder of the line — a remote-supplied count near INT_MAX
        // would otherwise make `cursorCol + n` overflow to a negative value, the loop
        // then index a large negative column and throw ArrayIndexOutOfBoundsException,
        // killing the session. Mirrors the clamp in deleteChars().
        n = Math.min(n, cols - cursorCol);
        if (n <= 0) return;
        for (int c = cols - 1; c >= cursorCol + n; c--)
            activeBuffer[cursorRow][c].copyFrom(activeBuffer[cursorRow][c - n]);
        for (int c = cursorCol; c < cursorCol + n && c < cols; c++)
            eraseCell(activeBuffer[cursorRow][c]);
    }

    private void scrollUp(int n)   { scrollRegion(n); }
    private void scrollDown(int n) { scrollRegion(-n); }

    private void processDSR(int n) {
        switch (n) {
            case 5 -> send("\033[0n");
            case 6 -> send("\033[" + (cursorRow + 1) + ";" + (cursorCol + 1) + "R");
            default -> { if (unhandledListener != null) unhandled(csiKey('n')); }
        }
    }

    private void sendDA() { send("\033[?1;2c"); }

    /** XTWINOPS (CSI Ps t): only the reports and the title stack. The window-manipulating
     *  operations (move, resize, iconify, raise…) are deliberately not honoured — a remote
     *  program must not be able to move or resize the window — and are only logged. */
    private void processXtwinops(int op) {
        switch (op) {
            case 18 -> send("\033[8;" + rows + ";" + cols + "t");      // text area, characters
            case 19 -> send("\033[9;" + rows + ";" + cols + "t");      // screen, characters
            case 14 -> {                                               // text area, pixels
                if (cellPixelW <= 0) { unhandled(csiKey('t')); return; }
                send("\033[4;" + rows * cellPixelH + ";" + cols * cellPixelW + "t");
            }
            case 16 -> {                                               // character cell, pixels
                if (cellPixelW <= 0) { unhandled(csiKey('t')); return; }
                send("\033[6;" + cellPixelH + ";" + cellPixelW + "t");
            }
            // Title stack: programs that set the title push the shell's first and pop it on
            // exit, so the title comes back (ncurses sends 22 / 23 with the alternate screen).
            case 22 -> {
                if (titleStack.size() >= MAX_TITLE_STACK) titleStack.removeLast();
                titleStack.push(currentTitle);
            }
            case 23 -> { if (!titleStack.isEmpty()) setTitle(titleStack.pop()); }
            default -> { if (unhandledListener != null) unhandled(csiKey('t')); }
        }
    }

    // -----------------------------------------------------------------------
    // SGR
    // -----------------------------------------------------------------------
    private void processSGR() {
        if (params.isEmpty()) params.add(0);
        for (int i = 0; i < params.size(); i++) {
            int p = params.get(i);
            List<Integer> subs = csiSubs.get(i);
            if (subs != null) { applySgrSubParams(p, subs); continue; }
            switch (p) {
                case 0  -> currentAttrs.resetAttrs();
                case 1  -> currentAttrs.bold      = true;
                case 2  -> currentAttrs.dim       = true;
                case 3  -> currentAttrs.italic    = true;
                case 8  -> currentAttrs.invisible = true;
                case 9  -> currentAttrs.strike    = true;
                case 23 -> currentAttrs.italic    = false;
                case 28 -> currentAttrs.invisible = false;
                case 29 -> currentAttrs.strike    = false;
                case 4  -> currentAttrs.underline = true;
                case 5  -> currentAttrs.blink     = true;
                case 7  -> currentAttrs.reverse   = true;
                case 22 -> { currentAttrs.bold = false; currentAttrs.dim = false; }  // "normal intensity" ends both
                case 24 -> currentAttrs.underline = false;
                case 25 -> currentAttrs.blink     = false;
                case 27 -> currentAttrs.reverse   = false;
                case 39 -> currentAttrs.fgColor   = DEFAULT_COLOR;
                case 49 -> currentAttrs.bgColor   = DEFAULT_COLOR;
                default -> {
                    if      (p >= 30  && p <= 37)  currentAttrs.fgColor = p - 30;
                    else if (p >= 40  && p <= 47)  currentAttrs.bgColor = p - 40;
                    else if (p >= 90  && p <= 97)  currentAttrs.fgColor = p - 90  + 8;
                    else if (p >= 100 && p <= 107) currentAttrs.bgColor = p - 100 + 8;
                    else if (p == 38 && i + 2 < params.size() && params.get(i + 1) == 5)
                        { currentAttrs.fgColor = params.get(i + 2); i += 2; }
                    else if (p == 48 && i + 2 < params.size() && params.get(i + 1) == 5)
                        { currentAttrs.bgColor = params.get(i + 2); i += 2; }
                    else if (p == 38 && i + 4 < params.size() && params.get(i + 1) == 2)
                        { currentAttrs.fgColor = 256 + encodeRGB(params.get(i+2),params.get(i+3),params.get(i+4)); i += 4; }
                    else if (p == 48 && i + 4 < params.size() && params.get(i + 1) == 2)
                        { currentAttrs.bgColor = 256 + encodeRGB(params.get(i+2),params.get(i+3),params.get(i+4)); i += 4; }
                    // Underline colour: not drawn, but its arguments must be consumed — read as
                    // attributes, "58;5;196" turned blink on (the 5) and ignored the colour.
                    else if (p == 58 && i + 2 < params.size() && params.get(i + 1) == 5)
                        { i += 2; unhandled("SGR 58"); }
                    else if (p == 58 && i + 4 < params.size() && params.get(i + 1) == 2)
                        { i += 4; unhandled("SGR 58"); }
                    // A 38/48/58 colour in a form not handled above: stop here rather than read
                    // its arguments as attributes of their own.
                    else if (p == 38 || p == 48 || p == 58)
                        { unhandled("SGR " + p); i = params.size(); }
                    // dim, italic, conceal, strike-through, overline…
                    else if (unhandledListener != null) unhandled("SGR " + p);
                }
            }
        }
    }

    /** One SGR parameter written with colon sub-parameters ("4:3", "38:2::R:G:B", "38:5:N"). */
    private void applySgrSubParams(int p, List<Integer> subs) {
        switch (p) {
            case 4 -> {
                // 4:0 is "no underline"; 4:1 single, 4:2 double, 4:3 curly, 4:4 dotted, 4:5
                // dashed. Only a single underline can be drawn, so every style maps to it.
                int style = subs.isEmpty() ? 1 : subs.get(0);
                currentAttrs.underline = style != 0;
                if (style > 1) unhandled("SGR 4:" + style, "drawn as a single underline");
            }
            case 38, 48 -> {
                int color = colorFromSubParams(subs);
                if (color == Integer.MIN_VALUE) { unhandled("SGR " + p + " (unsupported colour form)"); return; }
                if (p == 38) currentAttrs.fgColor = color; else currentAttrs.bgColor = color;
            }
            case 58 -> unhandled("SGR 58");
            default -> unhandled("SGR " + p + " (with sub-parameters)");
        }
    }

    /**
     * Colour from the sub-parameters of 38/48: "5:N" (indexed) or "2:…" (RGB). The RGB form is
     * written two ways in the wild — the ITU form "2:CS:R:G:B" with a colour-space id (often
     * left empty, "38:2::R:G:B"), and the common shorthand "2:R:G:B" — told apart by how many
     * sub-parameters there are. Returns Integer.MIN_VALUE for anything else.
     */
    private int colorFromSubParams(List<Integer> s) {
        if (s.size() >= 2 && s.get(0) == 5) return s.get(1);
        if (s.size() >= 5 && s.get(0) == 2) return 256 + encodeRGB(s.get(2), s.get(3), s.get(4));
        if (s.size() == 4 && s.get(0) == 2) return 256 + encodeRGB(s.get(1), s.get(2), s.get(3));
        return Integer.MIN_VALUE;
    }

    private static int encodeRGB(int r, int g, int b) {
        return ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    // -----------------------------------------------------------------------
    // Alternate screen buffer
    // -----------------------------------------------------------------------
    /**
     * Enters the alternate screen (DECSET 47/1047/1049).
     *
     * <p>Idempotent, matching xterm's {@code ToAlternate()}: a request to enter while already on
     * the alternate screen does nothing at all — it neither clears the buffer nor re-saves the
     * cursor. Programs re-emit the sequence freely (Claude Code's CLI sends it on every full
     * repaint), and treating each one as a fresh entry would either wipe the screen the program
     * still believes it owns, or — as this emulator did until build 277 by counting nesting
     * depth — leave the terminal unable to ever get back to the primary buffer.
     */
    private void activateAltBuffer(boolean saveState) {
        if (altBufferActive) return;
        if (saveState) {
            altCursorSaved       = true;
            altSavedRow          = cursorRow;
            altSavedCol          = cursorCol;
            altSavedScrollTop    = scrollTop;
            altSavedScrollBottom = scrollBottom;
            altSavedG0LineDrawing = g0LineDrawing;
            altSavedG1LineDrawing = g1LineDrawing;
            altSavedUseG1        = useG1;
            altSavedAppCursorKeys = appCursorKeys;
            altSavedAttrs.copyFrom(currentAttrs);
        }
        for (TerminalCell[] row : alternateBuffer) for (TerminalCell c : row) c.clear();
        altBufferActive = true;
        activeBuffer    = alternateBuffer;
        cursorRow = 0; cursorCol = 0; wrapPending = false;
        scrollTop = 0; scrollBottom = rows - 1;
        g0LineDrawing = false; g1LineDrawing = false; useG1 = false;
        currentAttrs.clear();
        notifyAltBufferChanged();
    }

    /**
     * Leaves the alternate screen (DECRST 47/1047/1049), restoring the primary buffer.
     *
     * <p>Unconditional, matching xterm's {@code FromAlternate()}: whenever the terminal is on the
     * alternate screen, this request returns it to the primary one. There is no notion of a
     * partial or nested exit — a program that wants the alternate screen back simply asks for it
     * again. The alternate buffer's contents are deliberately left untouched, so a program that
     * re-enters immediately finds what it drew rather than a blank screen it never asked to clear.
     */
    private void deactivateAltBuffer(boolean restoreState) {
        if (!altBufferActive) return;
        altBufferActive = false;
        activeBuffer    = primaryBuffer;
        if (restoreState) {
            cursorRow    = altSavedRow;
            cursorCol    = altSavedCol;
            scrollTop    = altSavedScrollTop;
            scrollBottom = altSavedScrollBottom;
            g0LineDrawing = altSavedG0LineDrawing;
            g1LineDrawing = altSavedG1LineDrawing;
            useG1         = altSavedUseG1;
            appCursorKeys = altSavedAppCursorKeys;
            currentAttrs.copyFrom(altSavedAttrs);
        } else {
            scrollTop = 0; scrollBottom = rows - 1;
            g0LineDrawing = false; g1LineDrawing = false; useG1 = false;
            currentAttrs.clear();
        }
        wrapPending = false;
        notifyAltBufferChanged();
    }

    /**
     * DECRST 1049: leave the alternate screen AND restore the cursor saved on entry — and the
     * restore happens even when we are already on the normal screen, as xterm does. ncurses
     * relies on it: when a program is resized it tears the screen down twice in a row, moving the
     * cursor to the bottom line in between, and only a second restore puts the cursor back where
     * the shell left it (right under the command). Skipping that second exit left the shell
     * prompt stranded on the last line.
     *
     * <p>Only 1049 does this: 47/1047 never saved a cursor of their own. Nothing is restored if no
     * entry ever saved one, so a stray exit on a fresh terminal leaves the cursor alone.
     */
    private void exitAltScreen1049() {
        boolean wasAlternate = altBufferActive;
        deactivateAltBuffer(true);
        if (!wasAlternate && altCursorSaved) {
            cursorRow   = Math.min(altSavedRow, rows - 1);
            cursorCol   = Math.min(altSavedCol, cols - 1);
            wrapPending = false;
        }
    }

    // -----------------------------------------------------------------------
    // Cursor & scroll helpers
    // -----------------------------------------------------------------------
    private void moveCursor(int row, int col) {
        cursorRow   = Math.max(0, Math.min(rows - 1, row));
        cursorCol   = Math.max(0, Math.min(cols - 1, col));
        wrapPending = false;
    }

    /**
     * CUP/HVP. {@code row} arrives 0-based and screen-relative; under DECOM it is instead
     * relative to the scrolling region's top margin, and the cursor cannot be placed outside
     * the region.
     */
    private void cup(int row, int col) {
        if (originMode) moveCursor(Math.min(scrollTop + row, scrollBottom), col);
        else            moveCursor(row, col);
    }

    /** Vertical cursor movement (CUU/CUD): under DECOM the cursor stays inside the scrolling
     *  region rather than running to the screen edges. */
    private void moveCursorInRegion(int row, int col) {
        if (originMode) row = Math.max(scrollTop, Math.min(scrollBottom, row));
        moveCursor(row, col);
    }

    private void saveCursor() {
        savedRow = cursorRow; savedCol = cursorCol;
        savedAttrs.copyFrom(currentAttrs);
        savedG0LineDrawing = g0LineDrawing;
        savedG1LineDrawing = g1LineDrawing;
        savedUseG1         = useG1;
        savedOriginMode    = originMode;
    }

    private void restoreCursor() {
        cursorRow   = Math.min(savedRow, rows - 1);
        cursorCol   = Math.min(savedCol, cols - 1);
        currentAttrs.copyFrom(savedAttrs);
        g0LineDrawing = savedG0LineDrawing;
        g1LineDrawing = savedG1LineDrawing;
        useG1         = savedUseG1;
        originMode    = savedOriginMode;
        wrapPending = false;
    }

    private void lineFeed() {
        if (cursorRow == scrollBottom) scrollRegion(1);
        else cursorRow = Math.min(cursorRow + 1, rows - 1);
        wrapPending = false;
    }

    private void advanceLine() { lineFeed(); }

    /** Rebuilds the tab stops at the power-on default: every 8th column. */
    private void resetTabStops() {
        tabStops = new boolean[Math.max(1, cols)];
        for (int c = 8; c < tabStops.length; c += 8) tabStops[c] = true;
    }

    /** HTS (ESC H) — set a tab stop at the cursor's column. */
    private void hts() {
        if (cursorCol >= 0 && cursorCol < tabStops.length) tabStops[cursorCol] = true;
    }

    /** TBC (CSI g): 0 clears the stop under the cursor, 3 clears every stop. */
    private void tbc(int mode) {
        if (mode == 3) {
            java.util.Arrays.fill(tabStops, false);
        } else if (mode == 0 && cursorCol >= 0 && cursorCol < tabStops.length) {
            tabStops[cursorCol] = false;
        }
    }

    private void advanceTab() {
        for (int c = cursorCol + 1; c < cols && c < tabStops.length; c++) {
            if (tabStops[c]) { cursorCol = c; wrapPending = false; return; }
        }
        // No stop left on this line — TAB parks at the right margin.
        cursorCol   = Math.max(0, cols - 1);
        wrapPending = false;
    }

    /** CHT (CSI n I): n forward tabs. Capped at the line width — past that every extra tab is a
     *  no-op at the right margin, and n comes from the remote side. */
    private void forwardTabs(int n) {
        for (int i = Math.min(n, cols); i > 0; i--) advanceTab();
    }

    /** CBT (CSI n Z): back n tab stops; with none left the cursor stops at column 0. ncurses
     *  uses it (terminfo cbt) to move left across a form or menu. */
    private void backTabs(int n) {
        for (int i = Math.min(n, cols); i > 0 && cursorCol > 0; i--) {
            int c = cursorCol - 1;
            while (c > 0 && !(c < tabStops.length && tabStops[c])) c--;
            cursorCol = c;
        }
        wrapPending = false;
    }

    /** SM/RM (CSI Ps h / CSI Ps l, no prefix): ANSI modes. Only IRM (4) is implemented. */
    private void setAnsiModes(boolean on) {
        if (params.isEmpty()) params.add(0);
        for (int mode : params) {
            if (mode == 4) insertMode = on;
            else if (unhandledListener != null) unhandled("CSI " + mode + " " + (on ? 'h' : 'l'));
        }
    }

    /**
     * Scrolls the scroll region by {@code n} lines.
     * Positive = scroll up (new blank line at bottom);
     * Negative = scroll down (new blank line at top).
     */
    private void scrollRegion(int n) {
        // Clamp the repeat count to the scroll-region height: beyond that the region
        // is already fully blanked and further iterations are no-ops. An unclamped
        // remote-supplied count (up to ~2 billion via CSI S/T) would otherwise spin
        // this O(rows*cols) loop for a very long time while holding the emulator's
        // synchronized lock, freezing the UI thread. Mirrors insertLines/deleteLines.
        int regionHeight = scrollBottom - scrollTop + 1;
        if (n > 0) {
            n = Math.min(n, regionHeight);
            for (int i = 0; i < n; i++) {
                // Feed scrollback only from primary buffer when the region covers the whole screen
                if (!altBufferActive && scrollTop == 0 && scrollBottom == rows - 1) {
                    TerminalCell[] saved = new TerminalCell[cols];
                    for (int c = 0; c < cols; c++) saved[c] = new TerminalCell(primaryBuffer[0][c]);
                    scrollback.add(saved);
                    if (scrollback.size() > MAX_SCROLLBACK) scrollback.remove(0);
                }
                for (int r = scrollTop; r < scrollBottom; r++)
                    for (int c = 0; c < cols; c++) activeBuffer[r][c].copyFrom(activeBuffer[r + 1][c]);
                clearLineRange(scrollBottom, 0, cols);
            }
        } else {
            n = Math.min(-n, regionHeight);
            for (int i = 0; i < n; i++) {
                for (int r = scrollBottom; r > scrollTop; r--)
                    for (int c = 0; c < cols; c++) activeBuffer[r][c].copyFrom(activeBuffer[r - 1][c]);
                clearLineRange(scrollTop, 0, cols);
            }
        }
    }

    // -----------------------------------------------------------------------
    // Write / clear helpers
    // -----------------------------------------------------------------------
    private void writeCell(int row, int col, int ch) {
        if (row < 0 || row >= rows || col < 0 || col >= cols) return;
        TerminalCell cell = activeBuffer[row][col];
        cell.character = ch;
        cell.fgColor   = currentAttrs.fgColor;
        cell.bgColor   = currentAttrs.bgColor;
        cell.bold      = currentAttrs.bold;
        cell.underline = currentAttrs.underline;
        cell.reverse   = currentAttrs.reverse;
        cell.blink     = currentAttrs.blink;
        cell.dim       = currentAttrs.dim;
        cell.italic    = currentAttrs.italic;
        cell.invisible = currentAttrs.invisible;
        cell.strike    = currentAttrs.strike;
        // Caller sets this afterward for the trailer half of a wide glyph; any ordinary write
        // must clear a stale flag left by a wide glyph previously occupying this column.
        cell.wideTrailer = false;
    }

    private void clearLineRange(int row, int colStart, int colEnd) {
        if (row < 0 || row >= rows) return;
        for (int c = colStart; c < colEnd && c < cols; c++)
            eraseCell(activeBuffer[row][c]);
    }

    /**
     * Erases a single cell using the current SGR background colour.
     * VT100 spec (background-color-erase): erase operations fill with space + the CURRENT SGR
     * background, unconditionally. That includes clearing the cell back to DEFAULT_COLOR when
     * the current background is default — an erase after \e[0m must leave no colour behind.
     *
     * An earlier revision kept a cell's existing colour here when the alt buffer was active and
     * the current background was default, to hide "black stripes" seen in ncurses TUI apps
     * (YaST). That was a symptom-level patch: the real cause, found hours later, was deleteChars
     * using System.arraycopy on the TerminalCell[] — copying references, so cells in a row
     * aliased one object and writes corrupted their neighbours (fixed in build 30, the deep-copy
     * copyFrom loop). ncurses/MC lean heavily on deleteChars, which is why the corruption showed
     * up there. With that root cause gone the workaround was obsolete, and it actively broke
     * modern TUI apps: an erased cell kept its old background, leaving solid coloured blocks
     * stuck to screen positions, smeared further by scrollRegion() erasing rows that still held
     * their previous cells.
     */
    private void eraseCell(TerminalCell cell) {
        cell.character   = ' ';
        cell.wideTrailer = false;
        cell.fgColor     = DEFAULT_COLOR;
        cell.bgColor     = currentAttrs.bgColor;
        cell.bold      = false;
        cell.underline = false;
        cell.reverse   = false;
        cell.blink     = false;
        cell.dim       = false;
        cell.italic    = false;
        cell.invisible = false;
        cell.strike    = false;
    }

    // -----------------------------------------------------------------------
    // Send data back to SSH channel
    // -----------------------------------------------------------------------
    /** Cap on queued responses so a server streaming endless DSR/DA requests can't grow the
     *  queue without bound (reflected write-amplification). Real usage drains after each read. */
    private static final int MAX_PENDING_RESPONSES = 256;

    private void send(String s) {
        if (pendingResponses.size() < MAX_PENDING_RESPONSES)
            pendingResponses.add(s.getBytes(StandardCharsets.US_ASCII));
    }

    /** Drain queued terminal responses and deliver them via the dataListener.
     *  Called by the SSH reader thread AFTER processBytes returns (outside the lock). */
    public void flushResponses() {
        if (dataListener == null) { pendingResponses.clear(); return; }
        byte[] data;
        while ((data = pendingResponses.poll()) != null) {
            dataListener.onData(data);
        }
    }

    private void notifyChange() {
        if (changeListener != null) changeListener.onChange();
    }

    private void notifyAltBufferChanged() {
        if (altBufferListener != null) altBufferListener.onAltBufferChanged(altBufferActive);
    }

    // -----------------------------------------------------------------------
    // State snapshot (debug tracing)
    // -----------------------------------------------------------------------

    /**
     * Serializes the complete visible state of this emulator as one line of JSON, for correlating
     * a byte trace against what the screen actually held at that moment (see {@link TerminalTrace}).
     *
     * <p>Both screen buffers are always included, not just the active one — the whole point of a
     * snapshot is usually to check that an alternate-screen switch preserved the primary buffer
     * correctly. Each buffer is emitted as {@code text} (one string per row, trailing spaces kept
     * so a cleared cell stays distinguishable from a written space) plus {@code attrs}, which is
     * run-length encoded per row as {@code [firstCol, lastCol, {attrs}]} triples; an attribute at
     * its default value is omitted from the object, so an untouched row collapses to one empty run.
     *
     * <p>Scrollback is deliberately excluded — it can hold {@link #MAX_SCROLLBACK} rows and would
     * dwarf everything else — but its current size is reported so its growth remains visible.
     *
     * <p>Synchronized like every other public method, so the snapshot is taken between byte
     * batches and can never catch the parser mid-sequence.
     */
    public synchronized String dumpState() {
        StringBuilder sb = new StringBuilder(8192);
        sb.append('{');
        sb.append("\"rows\":").append(rows);
        sb.append(",\"cols\":").append(cols);
        sb.append(",\"cursor\":[").append(cursorRow).append(',').append(cursorCol).append(']');
        sb.append(",\"cursorVisible\":").append(cursorVisible);
        sb.append(",\"wrapPending\":").append(wrapPending);
        sb.append(",\"active\":\"").append(altBufferActive ? "alternate" : "primary").append('"');
        sb.append(",\"altBufferActive\":").append(altBufferActive);
        sb.append(",\"scroll\":[").append(scrollTop).append(',').append(scrollBottom).append(']');
        sb.append(",\"originMode\":").append(originMode);
        sb.append(",\"autoWrap\":").append(autoWrap);
        sb.append(",\"insertMode\":").append(insertMode);
        sb.append(",\"mouseMode\":").append(mouseMode);
        sb.append(",\"mouseEncoding\":").append(mouseEncoding);
        sb.append(",\"focusEvents\":").append(focusEvents);
        sb.append(",\"altScroll\":").append(altScroll);
        sb.append(",\"appCursorKeys\":").append(appCursorKeys);
        sb.append(",\"bracketedPaste\":").append(bracketedPaste);
        sb.append(",\"g0LineDrawing\":").append(g0LineDrawing);
        sb.append(",\"g1LineDrawing\":").append(g1LineDrawing);
        sb.append(",\"useG1\":").append(useG1);
        sb.append(",\"parserState\":\"").append(state).append('"');
        sb.append(",\"utf8Remaining\":").append(utf8Remaining);
        sb.append(",\"scrollbackLines\":").append(scrollback.size());
        sb.append(",\"savedCursor\":[").append(savedRow).append(',').append(savedCol).append(']');
        sb.append(",\"altSavedCursor\":[").append(altSavedRow).append(',').append(altSavedCol).append(']');
        sb.append(",\"altSavedScroll\":[").append(altSavedScrollTop).append(',').append(altSavedScrollBottom).append(']');

        sb.append(",\"currentAttrs\":");
        appendAttrs(sb, currentAttrs);

        sb.append(",\"tabStops\":[");
        boolean firstStop = true;
        for (int c = 0; c < tabStops.length; c++) {
            if (!tabStops[c]) continue;
            if (!firstStop) sb.append(',');
            sb.append(c);
            firstStop = false;
        }
        sb.append(']');

        sb.append(",\"primary\":");
        appendBuffer(sb, primaryBuffer);
        sb.append(",\"alternate\":");
        appendBuffer(sb, alternateBuffer);

        sb.append('}');
        return sb.toString();
    }

    private static void appendBuffer(StringBuilder sb, TerminalCell[][] buffer) {
        sb.append("{\"text\":[");
        for (int r = 0; r < buffer.length; r++) {
            if (r > 0) sb.append(',');
            sb.append('"');
            for (TerminalCell cell : buffer[r]) appendJsonChar(sb, cell.character);
            sb.append('"');
        }
        sb.append("],\"attrs\":[");
        for (int r = 0; r < buffer.length; r++) {
            if (r > 0) sb.append(',');
            appendAttrRuns(sb, buffer[r]);
        }
        sb.append("]}");
    }

    /** Run-length encodes one row's attributes into {@code [[first,last,{...}],...]}. */
    private static void appendAttrRuns(StringBuilder sb, TerminalCell[] row) {
        sb.append('[');
        int runStart = 0;
        boolean firstRun = true;
        for (int c = 1; c <= row.length; c++) {
            if (c < row.length && sameAttrs(row[c], row[runStart])) continue;
            if (!firstRun) sb.append(',');
            sb.append('[').append(runStart).append(',').append(c - 1).append(',');
            appendAttrs(sb, row[runStart]);
            sb.append(']');
            firstRun = false;
            runStart = c;
        }
        sb.append(']');
    }

    private static boolean sameAttrs(TerminalCell a, TerminalCell b) {
        return a.fgColor == b.fgColor && a.bgColor == b.bgColor
            && a.bold == b.bold && a.underline == b.underline
            && a.reverse == b.reverse && a.blink == b.blink
            && a.dim == b.dim && a.italic == b.italic
            && a.invisible == b.invisible && a.strike == b.strike
            && a.wideTrailer == b.wideTrailer;
    }

    /** Emits only the attributes that differ from a freshly cleared cell, so the common case of
     *  untouched default text costs two characters instead of seventy. */
    private static void appendAttrs(StringBuilder sb, TerminalCell cell) {
        sb.append('{');
        boolean first = true;
        if (cell.fgColor != DEFAULT_COLOR) { sb.append("\"fg\":").append(cell.fgColor); first = false; }
        if (cell.bgColor != DEFAULT_COLOR) { if (!first) sb.append(','); sb.append("\"bg\":").append(cell.bgColor); first = false; }
        if (cell.bold)        { if (!first) sb.append(','); sb.append("\"bold\":true");      first = false; }
        if (cell.underline)   { if (!first) sb.append(','); sb.append("\"underline\":true"); first = false; }
        if (cell.reverse)     { if (!first) sb.append(','); sb.append("\"reverse\":true");   first = false; }
        if (cell.blink)       { if (!first) sb.append(','); sb.append("\"blink\":true");     first = false; }
        if (cell.dim)         { if (!first) sb.append(','); sb.append("\"dim\":true");       first = false; }
        if (cell.italic)      { if (!first) sb.append(','); sb.append("\"italic\":true");    first = false; }
        if (cell.invisible)   { if (!first) sb.append(','); sb.append("\"invisible\":true"); first = false; }
        if (cell.strike)      { if (!first) sb.append(','); sb.append("\"strike\":true");    first = false; }
        if (cell.wideTrailer) { if (!first) sb.append(','); sb.append("\"wide\":true");      }
        sb.append('}');
    }

    /** Appends one code point as JSON string content, escaping what JSON forbids and encoding
     *  astral characters (emoji, Nerd Font private-use icons) as a surrogate pair. */
    private static void appendJsonChar(StringBuilder sb, int codePoint) {
        switch (codePoint) {
            case '"'  -> { sb.append("\\\""); return; }
            case '\\' -> { sb.append("\\\\"); return; }
            case '\n' -> { sb.append("\\n");  return; }
            case '\r' -> { sb.append("\\r");  return; }
            case '\t' -> { sb.append("\\t");  return; }
            default -> { }
        }
        if (codePoint < 0x20 || codePoint == 0x7F) {
            sb.append(String.format("\\u%04x", codePoint));
        } else if (codePoint <= 0xFFFF) {
            sb.append((char) codePoint);
        } else {
            sb.append(Character.toChars(codePoint));
        }
    }

    // -----------------------------------------------------------------------
    // Read access for the renderer  (call inside synchronized block)
    // -----------------------------------------------------------------------
    public synchronized int  getRows()            { return rows; }
    public synchronized int  getCols()            { return cols; }
    public synchronized int  getCursorRow()       { return cursorRow; }
    public synchronized int  getCursorCol()       { return cursorCol; }
    public synchronized boolean isCursorVisible() { return cursorVisible; }
    public synchronized boolean isAppCursorKeys() { return appCursorKeys; }
    public synchronized int  getScrollbackSize()  { return scrollback.size(); }
    public synchronized boolean isAltBufferActive() { return altBufferActive; }
    /** True when the program has enabled DECSET 2004 and expects pasted text to arrive wrapped
     *  in ESC[200~ / ESC[201~. */
    public synchronized boolean isBracketedPaste()  { return bracketedPaste; }

    /**
     * Returns the cell at visible row {@code visibleRow}, column {@code col},
     * with {@code scrollOffset} lines scrolled back (0 = showing current buffer bottom).
     */
    public synchronized TerminalCell getCell(int visibleRow, int col, int scrollOffset) {
        int histSize  = scrollback.size();
        int totalRows = histSize + rows;
        int absRow    = visibleRow + (totalRows - rows - scrollOffset);
        return getCellAbs(absRow, col);
    }

    /**
     * Returns the cell at absolute buffer row {@code absRow} (0 = oldest scrollback line,
     * scrollback + live buffer height as the exclusive upper bound — out-of-range rows return
     * null rather than throwing), independent of any viewport/scrollOffset. Used for text
     * selections, whose extent must stay anchored to specific content even as the user scrolls,
     * rather than to whatever happens to be on-screen right now.
     */
    public synchronized TerminalCell getCellAbs(int absRow, int col) {
        int histSize = scrollback.size();
        if (absRow < 0 || absRow >= histSize + rows) return null;
        if (absRow < histSize) {
            TerminalCell[] row = scrollback.get(absRow);
            return col < row.length ? row[col] : null;
        }
        int bufRow = absRow - histSize;
        if (col >= cols) return null;
        return activeBuffer[bufRow][col];
    }

    // -----------------------------------------------------------------------
    // Color resolution
    // -----------------------------------------------------------------------
    public static int resolveColor(int color) {
        if (color == DEFAULT_COLOR) return -1;
        if (color > 255)            return color & 0xFFFFFF;   // inline RGB
        return PALETTE[color & 0xFF];
    }

    // -----------------------------------------------------------------------
    // xterm-256 palette
    // -----------------------------------------------------------------------
    private static int[] buildPalette() {
        int[] p = new int[256];
        p[0]  = rgb(0,0,0);         p[1]  = rgb(128,0,0);     p[2]  = rgb(0,128,0);
        p[3]  = rgb(128,128,0);     p[4]  = rgb(0,0,128);     p[5]  = rgb(128,0,128);
        p[6]  = rgb(0,128,128);     p[7]  = rgb(192,192,192);
        p[8]  = rgb(85,85,85);      p[9]  = rgb(255,85,85);   p[10] = rgb(85,255,85);
        p[11] = rgb(255,255,85);    p[12] = rgb(85,85,255);   p[13] = rgb(255,85,255);
        p[14] = rgb(85,255,255);    p[15] = rgb(255,255,255);
        for (int r = 0; r < 6; r++)
            for (int g = 0; g < 6; g++)
                for (int b = 0; b < 6; b++)
                    p[16+36*r+6*g+b] = rgb(r==0?0:55+40*r, g==0?0:55+40*g, b==0?0:55+40*b);
        for (int i = 0; i < 24; i++) { int v = 8+10*i; p[232+i] = rgb(v,v,v); }
        return p;
    }

    private static int rgb(int r, int g, int b) { return (r << 16) | (g << 8) | b; }

    // -----------------------------------------------------------------------
    // ACS line-drawing map (offsets from 0x60 = '`')
    // -----------------------------------------------------------------------
    //  Offset from 0x60 ('`'):
    //  0=` 1=a 2=b 3=c 4=d 5=e 6=f 7=g 8=h 9=i
    //  10=j 11=k 12=l 13=m 14=n 15=o 16=p 17=q 18=r 19=s
    //  20=t 21=u 22=v 23=w 24=x 25=y 26=z 27={ 28=| 29=} 30=~
    private static final char[] ACS_MAP = {
    //  `     a     b     c     d     e     f     g     h     i
        '◆',  '▒',  '·',  '·',  '·',  '·',  '°',  '±',  '·',  '·',
    //  j     k     l     m     n     o     p     q     r     s
        '┘',  '┐',  '┌',  '└',  '┼',  '─',  '─',  '─',  '─',  '_',
    //  t     u     v     w     x     y     z     {     |     }     ~
        '├',  '┤',  '┴',  '┬',  '│',  '≤',  '≥',  'π',  '≠',  '£',  '·'
    };
}
