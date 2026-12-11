package cn.yuegou.app

import android.content.Intent
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Open the actual SAF export twice and enumerate the reader's annotation list. */
@RunWith(AndroidJUnit4::class)
class StageReimportUi {
    @Test fun emittedCopyListsEachMarkOnce() {
        val name = InstrumentationRegistry.getArguments().getString("stageReimport")
        assumeTrue(name != null && name.matches(Regex("stage-[a-zA-Z0-9_-]+\\.pdf")))
        val inst = InstrumentationRegistry.getInstrumentation(); val ctx = inst.targetContext
        val dev = UiDevice.getInstance(inst); val file = File(ctx.cacheDir,"finished-outputs/$name")
        val uri = FileProvider.getUriForFile(ctx,"${ctx.packageName}.originals",file)
        val intent = Intent(Intent.ACTION_VIEW).setClass(ctx,MainActivity::class.java).setDataAndType(uri,"application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        fun click(label:String) = requireNotNull(dev.wait(Until.findObject(By.text(label)),10000)) { "Missing $label" }.click()
        repeat(2) {
            ActivityScenario.launch<MainActivity>(intent).use {
                click("全部批注")
                val labels = listOf("导入样本笔迹", "导入样本便签", "导入样本高亮", "建议改为 15 天", "请核对这一项")
                // The sticky page headers and excerpts make this a scrollable index on phones.
                // The total guards against duplicates outside the currently composed viewport.
                requireNotNull(dev.wait(Until.findObject(By.text("6 条批注 · 分布在 2 页")), 10000)) { "Unexpected annotation count" }
                val seen = mutableSetOf<String>()
                for (step in 0..8) {
                    for (value in labels) {
                        val entries = dev.findObjects(By.text(value))
                        assertTrue("Duplicate $value", entries.size <= 1)
                        if (entries.isNotEmpty()) seen += value
                    }
                    if (seen.containsAll(labels)) break
                    val list = dev.findObject(By.scrollable(true)) ?: break
                    if (!list.scroll(androidx.test.uiautomator.Direction.DOWN, .65f)) {
                        // The final partial scroll may reveal the last item.
                        for (value in labels) if (dev.hasObject(By.text(value))) seen += value
                        break
                    }
                }
                assertEquals(labels.toSet(), seen)
                click("关闭")
                if (!dev.hasObject(By.text("返回书架"))) dev.click(dev.displayWidth / 4,dev.displayHeight / 2)
                click("返回书架")
            }
        }
    }
}
