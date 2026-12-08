package net.hasht.app;

import static org.junit.Assert.assertEquals;

import java.util.Arrays;
import java.util.Collections;
import org.junit.Test;

public class SpeechChunksTest {
    @Test public void shortTextIsOneChunk() {
        assertEquals(Collections.singletonList("hello"), NativeSpeechPlugin.chunks("hello", 5));
    }

    @Test public void longTextSplitsBetweenWords() {
        assertEquals(Arrays.asList("one two ", "three ", "four"), NativeSpeechPlugin.chunks("one two three four", 8));
    }

    @Test public void anUnbrokenRunSplitsWithoutHalvingACharacter() {
        assertEquals(Arrays.asList("abc", "def", "g"), NativeSpeechPlugin.chunks("abcdefg", 3));
        assertEquals(Arrays.asList("ab", "\uD83D\uDE00c"), NativeSpeechPlugin.chunks("ab\uD83D\uDE00c", 3));
    }
}
