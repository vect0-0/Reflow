package cn.yuegou.app

import org.junit.Assert.*
import org.junit.Test

class ReaderUiTest {
    @Test fun sixDistinctNamedColorsAndCustomRgb() {
        assertEquals(6,InkColors.common.map { it.first }.distinct().size)
        assertEquals(6,InkColors.common.map { it.second }.distinct().size)
        for ((name,value) in InkColors.common) {
            assertEquals(name,InkColors.name(value)); assertEquals(value,InkColors.custom(InkColors.rgb(value)))
        }
        assertEquals(0x6612ABEF,InkColors.custom(" #12abEF "))
        listOf("fff","12345678","-12345","##ABCDEF", "zz2233").forEach { assertNull(InkColors.custom(it)) }
    }
    @Test fun overlayPreservesLegacyDefaultsAndWontObscureText() {
        assertEquals(0x777F90EC,InkColors.overlay(null,true)); assertEquals(0x66FFCA28,InkColors.overlay(null,false))
        assertEquals(0x66010203,InkColors.overlay(0xff010203.toInt(),true))
    }
    @Test fun immersiveTapAndMotion() {
        val ui = ReaderUi(); assertFalse(ui.flow.value.bars)
        ui.tap(); assertTrue(ui.flow.value.bars); ui.motion(); assertFalse(ui.flow.value.bars)
        ui.tap(); ui.tap(); assertFalse(ui.flow.value.bars)
    }
    @Test fun navigationFollowsWindowWidth() {
        val ui = ReaderUi();ui.navigate();ui.picked(true);assertTrue(ui.flow.value.navigation)
        ui.picked(false);assertFalse(ui.flow.value.navigation)
        ui.navigate();ui.tap();assertEquals(ReaderUiState(),ui.flow.value)
    }
    @Test fun contextMenuAvoidsRangeAndStaysOnScreen() {
        assertEquals(40,toolbarTop(100,120,200,48,12))
        assertEquals(42,toolbarTop(10,30,200,48,12))
        assertEquals(152,toolbarTop(5,190,200,48,12))
        assertEquals(0,toolbarTop(0,12,24,48,12))
    }
}
