package br.com.capoeirassh.ssh.terminal;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "Implicit CR in every LF" ({@link TerminalEmulator#setImplicitCrOnLf}) — added for raw serial
 * devices (Arduino/ESP32 firmware, embedded printf) that end lines with a bare LF. Without it the
 * next line starts in the column where the previous one ended (the "staircase").
 */
class TerminalEmulatorImplicitCrTest {

    private static void feed(TerminalEmulator emu, String s) {
        emu.processBytes(s.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String row(TerminalEmulator emu, int r, int len) {
        StringBuilder sb = new StringBuilder();
        for (int c = 0; c < len; c++) sb.appendCodePoint(emu.getCell(r, c, 0).character);
        return sb.toString();
    }

    @Test
    void bareLf_withoutTheOption_keepsTheColumn_likeARealTerminal() {
        TerminalEmulator emu = new TerminalEmulator(80, 24);
        feed(emu, "AB\nCD");
        assertEquals("AB", row(emu, 0, 2));
        assertEquals("  CD", row(emu, 1, 4), "the default must stay standard: LF moves down only");
    }

    @Test
    void bareLf_withTheOption_returnsToColumnZero() {
        TerminalEmulator emu = new TerminalEmulator(80, 24);
        emu.setImplicitCrOnLf(true);
        feed(emu, "AB\nCD");
        assertEquals("AB", row(emu, 0, 2));
        assertEquals("CD", row(emu, 1, 2));
    }

    @Test
    void crLf_isUnaffectedByTheOption() {
        TerminalEmulator emu = new TerminalEmulator(80, 24);
        emu.setImplicitCrOnLf(true);
        feed(emu, "AB\r\nCD\r\nEF");
        assertEquals("AB", row(emu, 0, 2));
        assertEquals("CD", row(emu, 1, 2));
        assertEquals("EF", row(emu, 2, 2));
        assertEquals(2, emu.getCursorRow(), "no extra blank line from the redundant CR");
    }

    @Test
    void withTheOption_aLineFeedAtTheEndOfAFullLine_doesNotLeaveAPendingWrap() {
        TerminalEmulator emu = new TerminalEmulator(5, 4);
        emu.setImplicitCrOnLf(true);
        feed(emu, "ABCDE\nF"); // exactly fills row 0, then a bare LF, then one more character
        assertEquals("ABCDE", row(emu, 0, 5));
        assertEquals("F", row(emu, 1, 1), "must not wrap an extra row: the pending wrap is cleared");
        assertEquals(' ', emu.getCell(2, 0, 0).character);
    }

    @Test
    void withTheOption_aMixedStream_staysAligned() {
        // What the ESP32 actually printed: CR+LF lines, then a bare-LF line, then another line.
        TerminalEmulator emu = new TerminalEmulator(80, 24);
        emu.setImplicitCrOnLf(true);
        feed(emu, "entry 0x400805f0\r\nBluepad32 firmware: v4.1.0\nPronto!\n");
        assertEquals("Pronto!", row(emu, 2, 7), "the line after a bare LF must start at column 0");
    }
}
