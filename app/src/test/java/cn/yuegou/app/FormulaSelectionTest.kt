package cn.yuegou.app

import cn.yuegou.engine.TextLocation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormulaSelectionTest {
    // Block formula group starts at page 55, interior pages 56..57, last page 57.
    private val group = 55
    private val end = 57

    @Test fun collapsedOrAbsentSelectionDoesNotRevealFormulaSource() {
        assertFalse(formulaGroupSelected(null, group, end))
        assertFalse(formulaGroupSelected(TextLocation(55, 0, 0), group, end))
        assertFalse(formulaGroupSelected(TextLocation(57, 4, 4), group, end))
        assertFalse(formulaGroupSelected(TextLocation(55, 0, 0), 0, 0))
        assertFalse(formulaGroupSelected(TextLocation(55, 0, 5), 0, 0))
    }

    @Test fun selectionEndingInFormulaGroupRevealsTheWholeGroup() {
        // Selection from prose before the group, ending on the group's start page.
        assertTrue(formulaGroupSelected(TextLocation(54, 5, 0, 55), group, end))
        // Selection begins on the group's start page and ends on a later page.
        assertTrue(formulaGroupSelected(TextLocation(55, 0, 5, 57), group, end))
        // Selection starts and ends inside the group.
        assertTrue(formulaGroupSelected(TextLocation(56, 1, 3), group, end))
        // Selection ends inside an interior page.
        assertTrue(formulaGroupSelected(TextLocation(53, 0, 2, 56), group, end))
    }

    @Test fun selectionOutsideTheGroupDoesNotChangeFormulaRendering() {
        assertFalse(formulaGroupSelected(TextLocation(30, 0, 5, 30), group, end))
        assertFalse(formulaGroupSelected(TextLocation(58, 0, 5, 60), group, end))
        // A group whose recorded end precedes its start is invalid and ignored.
        assertFalse(formulaGroupSelected(TextLocation(55, 0, 5, 56), group, 54))
    }
}
