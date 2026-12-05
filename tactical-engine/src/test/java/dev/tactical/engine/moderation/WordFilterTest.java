package dev.tactical.engine.moderation;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Uses harmless stand-in words: the filter does not care what the words are. */
class WordFilterTest {

    final WordFilter f = new WordFilter(Map.of(
            "racial", List.of("badword", "zug"),
            "sexist", List.of("back in the kitchen", "women cant play")));

    boolean hit(String s) {
        return f.find(s).isPresent();
    }

    @Test
    void findsPlainWordsAndCategory() {
        assertEquals("racial", f.find("you are a BadWord!").orElseThrow().category());
        assertTrue(hit("zug"));
        assertTrue(hit("zugs"));
    }

    @Test
    void undoesEvasions() {
        assertTrue(hit("b4dw0rd"), "look-alike characters");
        assertTrue(hit("baaaadwooord"), "stretched letters");
        assertTrue(hit("b.a.d.w.o.r.d"), "split by symbols");
        assertTrue(hit("b a d w o r d"), "split by spaces");
        assertTrue(hit("bädwörd"), "accents");
        assertTrue(hit("badwords"), "plural of a long entry");
    }

    @Test
    void wholeWordsOnly() {
        assertFalse(hit("zugzwang is a chess word"), "short entry inside a longer word");
        assertFalse(hit("unbadwordly"), "preceded by letters");
        assertFalse(hit("a zuga"), "short entries only take s / z");
        assertFalse(hit("nothing to see here"));
    }

    @Test
    void phrases() {
        assertTrue(hit("get BACK in the kitchen lol"));
        assertTrue(hit("women can't play this game"), "apostrophes dropped");
        assertTrue(hit("back...in   the kitchen"));
        assertFalse(hit("the kitchen is back in stock"));
    }
}
