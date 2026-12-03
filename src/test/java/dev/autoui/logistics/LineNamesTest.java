package dev.autoui.logistics;

import dev.autoui.logistics.LiveLineNetwork.LineSelection;
import dev.autoui.logistics.LiveLineNetwork.LineSelection.NameValidity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class LineNamesTest {
    @Test
    void removesControlCharactersAndTrimsOutsideWhitespace() {
        assertEquals("Iron Ore", LineSelection.cleanName(" \tIron\u0000 Ore\u202E\u007F \n"));
        assertEquals("", LineSelection.cleanName("\u0000 \t\u200B\u00A0"));
        assertEquals("Forge", LineSelection.cleanName("§Forge"));
    }

    @Test
    void capsTheGameTextLengthWithoutSplittingASurrogatePair() {
        assertEquals("x".repeat(32), LineSelection.cleanName("x".repeat(40)));
        assertEquals("x".repeat(31), LineSelection.cleanName("x".repeat(31) + "\uD83D\uDD27"));
        assertEquals("x".repeat(30) + "\uD83D\uDD27", LineSelection.cleanName("x".repeat(30) + "\uD83D\uDD27!"));
        assertEquals("x".repeat(31), LineSelection.cleanName("x".repeat(31) + " more"));
    }

    @Test
    void renameDraftAcceptsOnlyNonblankNamesWithSupportedCharacters() {
        assertEquals(NameValidity.VALID, LineSelection.validateDraft("  Iron Works \u00A0"));
        assertEquals(NameValidity.VALID, LineSelection.validateDraft("x".repeat(30) + "\uD83D\uDD27"));
        assertEquals(NameValidity.EMPTY, LineSelection.validateDraft(" \u00A0\u3000"));
        assertEquals(NameValidity.INVALID, LineSelection.validateDraft("Iron\u202E Works"));
        assertEquals(NameValidity.INVALID, LineSelection.validateDraft("Iron\u00A7 Works"));
        assertEquals(NameValidity.INVALID, LineSelection.validateDraft("\uD83D"));
        assertEquals(NameValidity.INVALID, LineSelection.validateDraft("x".repeat(33)));
    }
}
