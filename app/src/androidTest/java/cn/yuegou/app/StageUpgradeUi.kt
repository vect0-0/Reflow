package cn.yuegou.app

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StageUpgradeUi {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(inst)
    private fun text(s:String) = requireNotNull(device.wait(Until.findObject(By.text(s)),10000)) { "Missing $s" }
    private fun click(s:String) = text(s).click()
    private fun reader() {
        repeat(5) {
            if (device.wait(Until.hasObject(By.text("12 / 15")), 1000)) return
            device.click(device.displayWidth * 8 / 10, device.displayHeight / 2)
        }
        text("12 / 15")
    }
    private fun marks() {
        reader()
        click("全部批注")
        text("关闭")
        text("第 12 页 · 高亮")
        device.waitForIdle()
    }
    private fun action(body: String, label: String) {
        click(body)
        requireNotNull(device.wait(Until.findObject(By.desc("批注操作")), 10000)).click()
        click(label)
    }
    private fun resume() = requireNotNull(device.wait(
        Until.findObject(By.descStartsWith("继续阅读：stage-upgrade-15")), 15000
    )) { "Missing v8 resume entry" }
    private fun shelf() {
        click("关闭")
        reader()
        click("返回书架")
        resume()
    }
    private fun save() {
        if (device.hasObject(By.text("关闭"))) click("关闭")
        reader()
        click("保存副本")
        assertTrue(device.wait(Until.gone(By.text("保存副本")), 15000))
        reader()
        click("返回书架")
        resume()
    }

    @Test fun upgradeReopensEditDelete() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stageUpgrade")=="yes")
        val old = "升级前的整页便签"
        val updated = "升级后编辑便签"
        val intent = Intent(Intent.ACTION_MAIN).setClass(inst.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(intent).use {
            repeat(2) {
                resume().click()
                marks()
                assertEquals(1, device.findObjects(By.text(old)).size)
                assertEquals(1, device.findObjects(By.text("第 12 页 · 高亮")).size)
                shelf()
            }
            resume().click()
            marks()
            action(old, "编辑")
            text("编辑批注")
            device.findObject(By.clazz("android.widget.EditText")).text = updated
            click("完成")
            text(updated)
            save()
            resume().click()
            marks()
            action(updated, "删除")
            click("确认删除")
            device.waitForIdle()
            save()
            resume().click()
            marks()
            assertFalse(device.hasObject(By.text(updated)))
            assertFalse(device.hasObject(By.text(old)))
            assertEquals(1, device.findObjects(By.text("第 12 页 · 高亮")).size)
            shelf()
        }
    }
}
