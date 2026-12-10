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
                for (attempt in 0..4) {
                    if (dev.wait(Until.hasObject(By.text("更多")),1200)) break
                    dev.click(dev.displayWidth * 8 / 10,dev.displayHeight / 2)
                }
                click("更多"); click("全部批注")
                val labels = listOf("导入样本便签", "建议改为 15 天", "请核对这一项")
                for (value in labels) {
                    assertTrue("Missing $value", dev.wait(Until.hasObject(By.textContains(value)),8000))
                    assertEquals("Duplicate $value",1, dev.findObjects(By.textContains(value)).size)
                }
                click("关闭"); click("返回书架")
            }
        }
    }
}
