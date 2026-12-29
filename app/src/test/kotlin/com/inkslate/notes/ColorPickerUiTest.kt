package com.inkslate.notes

import android.content.Context
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w600dp-h900dp")
class ColorPickerUiTest {
    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences("pens", Context.MODE_PRIVATE)

    @Test fun mixerValidatesInputAndSavesTheSliderPreviewExactlyOnce() {
        val picks = mutableListOf<Int>()
        var closed = 0
        InkPalette(prefs).use { palette ->
            ComposePanel {
                InkColorPicker("选区改色", -1, palette, { closed++ }, { picks.add(it) })
            }.use { panel ->
                panel.click("调色与输入色值")
                fun enter(text: String) = panel.edit {
                    panel.find { SemanticsActions.SetText in it }[SemanticsActions.SetText].action!!(AnnotatedString(text))
                }
                enter("#12")
                panel.label("请输入 # 和 6 位十六进制数字，例如 #3689EF")
                assertTrue(SemanticsProperties.Disabled in panel.label("保存并使用"))
                assertTrue(palette.custom.isEmpty())
                enter("#1266af")
                panel.label("颜色预览 #1266AF")
                panel.edit { panel.label("蓝色通道")[SemanticsActions.SetProgress].action!!(57f) }
                panel.label("颜色预览 #126639")
                panel.click("保存并使用")
                assertEquals(listOf(0xff126639.toInt()), picks)
                assertEquals(picks, palette.custom)
                assertEquals(1, closed)
            }
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h600dp")
    fun narrowPickerRemovesOnlyTheChosenSwatchAndCanUseAnother() {
        val choices = mutableListOf<Int>()
        InkPalette(prefs).use { palette ->
            palette.add(0xffabcdef.toInt())
            palette.add(0xff123456.toInt())
            ComposePanel {
                InkColorPicker("颜色与粗细", -1, palette, {}, { choices.add(it) })
            }.use { panel ->
                panel.label("墨蓝 #18243A")
                panel.label("薄荷 #77E3C6")
                panel.click("删除")
                panel.click("删除自定义 #ABCDEF")
                assertTrue(choices.isEmpty())
                assertEquals(listOf(0xff123456.toInt()), palette.custom)
                panel.click("完成")
                panel.click("自定义 #123456")
                assertEquals(listOf(0xff123456.toInt()), choices)
            }
        }
    }

    @Test fun fullPaletteRejectsANewColorButAllowsAnExistingOne() {
        val choices = mutableListOf<Int>()
        InkPalette(prefs).use { palette ->
            repeat(InkPalette.LIMIT) { palette.add(0xffac1000.toInt() + it) }
            ComposePanel {
                InkColorPicker("选区改色", -1, palette, {}, { choices.add(it) })
            }.use { panel ->
                panel.click("调色与输入色值")
                assertTrue(SemanticsProperties.Disabled in panel.label("保存并使用"))
                panel.edit {
                    panel.find { SemanticsActions.SetText in it }[SemanticsActions.SetText]
                        .action!!(AnnotatedString("#AC1001"))
                }
                panel.click("使用")
                assertEquals(listOf(0xffac1001.toInt()), choices)
                assertEquals(24, palette.custom.size)
            }
        }
    }
}
