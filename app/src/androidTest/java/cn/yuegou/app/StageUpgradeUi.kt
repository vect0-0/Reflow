package cn.yuegou.app

import android.content.Intent
import android.os.SystemClock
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
        repeat(4) { if(!device.hasObject(By.text("更多"))) {device.click(device.displayWidth*8/10,device.displayHeight/2);device.wait(Until.hasObject(By.text("更多")),1200)} }
        text("12 / 15")
    }
    private fun marks() {reader();click("更多");click("批注列表");text("批注列表");device.waitForIdle()}
    private fun note(s:String) = "第 12 页 · 整页批注 $s"
    private fun action(s:String, label:String) {
        val row=text(note(s)); val y=row.visibleCenter.y
        val button=device.findObjects(By.text(label)).filter {it.visibleCenter.y>y}.minByOrNull{it.visibleCenter.y} ?: error("Missing $label")
        button.click()
    }
    private fun shelf() {click("关闭");reader();click("返回书架");text("继续阅读 ›")}
    private fun save() {click("关闭");reader();click("保存");SystemClock.sleep(800);reader();click("返回书架");text("继续阅读 ›")}
    @Test fun upgradeReopensEditDelete() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stageUpgrade")=="yes")
        val old="升级前的整页便签";val updated="升级后编辑便签"
        val c=inst.targetContext
        ActivityScenario.launch<MainActivity>(Intent(Intent.ACTION_MAIN).setClass(c,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)).use {
            repeat(2) { click("继续阅读 ›");marks();assertEquals(1,device.findObjects(By.text(note(old))).size);assertEquals(1,device.findObjects(By.textStartsWith("第 12 页 · 高亮")).size);shelf() }
            click("继续阅读 ›");marks();action(old,"编辑评论");text("编辑批注");device.findObject(By.clazz("android.widget.EditText")).text=updated;click("完成");text(note(updated));save()
            click("继续阅读 ›");marks();text(note(updated));action(updated,"删除");click("确认删除");save()
            click("继续阅读 ›");marks();assertFalse(device.hasObject(By.text(note(updated))));assertFalse(device.hasObject(By.text(note(old))));assertEquals(1,device.findObjects(By.textStartsWith("第 12 页 · 高亮")).size);shelf()
        }
    }
}
