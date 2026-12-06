// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public final class AeriAnswerFormatTest {
    private static AeriAnswerFormat.Answer parse(String text) {
        return AeriAnswerFormat.INSTANCE.parse(text);
    }

    private static List<String> marked(AeriAnswerFormat.Answer answer, AeriAnswerFormat.Style style) {
        List<String> matches = new ArrayList<>();
        for (var run : answer.getRuns()) {
            if (run.getStyle() == style) matches.add(answer.getText().substring(run.getStart(), run.getEnd()));
        }
        return matches;
    }

    @Test
    public void sectionsWrapAndListsKeepVisibleNumbers() {
        var answer = parse("A short answer.\n\n## In detail\n- **One** with *emphasis* [1, 2]\n  - Two\n4. Four\n> A quotation");
        assertEquals("A short answer.\n\nIn detail\n•  One with emphasis [1, 2]\n•  Two\n4.  Four\nA quotation", answer.getText());
        assertEquals(List.of("In detail"), marked(answer, AeriAnswerFormat.Style.HEADING));
        assertEquals(List.of("One"), marked(answer, AeriAnswerFormat.Style.BOLD));
        assertEquals(List.of("emphasis"), marked(answer, AeriAnswerFormat.Style.ITALIC));
        assertEquals(List.of("1", "2"), marked(answer, AeriAnswerFormat.Style.CITATION));
        assertEquals(List.of("A quotation"), marked(answer, AeriAnswerFormat.Style.QUOTE));
    }

    @Test
    public void codeStaysLiteralAndOnlyEvidenceCitationsAreActionCandidates() {
        var answer = parse("[Example](https://elsewhere.test) ![image](https://invalid.test/image) [3]\n```kotlin\n  val v = \"**raw** [4]\"\n\n  val other = 1\n```\n`[8]` and foo_bar_baz.");
        assertEquals("Example image [3]\n\n  val v = \"**raw** [4]\"\n\n  val other = 1\n\n[8] and foo_bar_baz.", answer.getText());
        assertEquals(List.of("3"), marked(answer, AeriAnswerFormat.Style.CITATION));
        assertEquals(2, marked(answer, AeriAnswerFormat.Style.CODE).size());
    }

    @Test
    public void unfinishedAndClosedMarkdownUseConsistentOutput() {
        assertEquals("**in progress", parse("**in progress").getText());
        var closed = parse("**in progress**");
        assertEquals(List.of("in progress"), marked(closed, AeriAnswerFormat.Style.BOLD));
        var fenced = parse("Before\n```\n  if (a < b)");
        assertEquals(List.of("  if (a < b)"), marked(fenced, AeriAnswerFormat.Style.CODE));
        assertTrue(parse("**bold and _italic_**").getText().contains("bold and italic"));
        assertFalse(parse("Escape \\*one\\*").getText().contains("\\"));
    }

    @Test
    public void incompleteMarkupAndLongCitationsStayBounded() {
        String longCode = "before" + "`".repeat(12_000) + "after";
        assertEquals(longCode, parse(longCode).getText());
        String longList = "[" + "1,".repeat(7_500) + "2]";
        assertEquals(longList, parse(longList).getText());
        assertTrue(marked(parse(longList), AeriAnswerFormat.Style.CITATION).isEmpty());
        assertEquals("Wikipedia reads.\n\nNext", parse("[Wikipedia](https://en.wikipedia.org/wiki/Test_(example)) reads.\n***\nNext").getText());
        assertEquals("Alt", parse("![Alt](javascript:alert(1))").getText());
    }

    @Test
    public void comparisonTableKeepsAllLabelsAndValuesInReadingOrder() {
        var table = parse("| Name | Time |\n| :--- | ---: |\n| Breakfast | 09:00 |\n| Lunch | 13:00 |\n\nDone.");
        assertEquals("Name  ·  Breakfast\nTime  ·  09:00\n\nName  ·  Lunch\nTime  ·  13:00\n\nDone.", table.getText());
        assertEquals(List.of("Name", "Time", "Name", "Time"), marked(table, AeriAnswerFormat.Style.BOLD));
        assertEquals("Wind | Rain", parse("Wind | Rain").getText());
    }
}
