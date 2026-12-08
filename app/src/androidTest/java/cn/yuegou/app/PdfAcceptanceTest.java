package cn.yuegou.app;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.os.RemoteException;
import android.view.WindowManager;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.regex.Pattern;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class PdfAcceptanceTest {
    private static final String FILE = "reflow-acceptance-15.pdf";
    private static final long TIMEOUT = 10000;
    private final UiDevice device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
    private final Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private ActivityScenario<MainActivity> activity;

    private void launch(Intent intent) {
        if (activity != null) activity.close();
        activity = ActivityScenario.launch(intent.setClass(app, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        activity.onActivity(a -> a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
    }

    private UiObject2 get(BySelector selector) {
        UiObject2 node = device.wait(Until.findObject(selector), TIMEOUT);
        assertNotNull("Missing UI element: " + selector, node);
        return node;
    }

    private UiObject2 text(String label) { return get(By.text(label)); }

    private void shelf() { text("打开 PDF"); device.waitForIdle(); }

    private void removePrompt() {
        // 仅操作夹具对应的菜单，不触碰书架中的其他文档。
        UiObject2 row = text(FILE);
        while (row != null) {
            UiObject2 menu = row.findObject(By.desc("更多操作"));
            if (menu != null) {
                assertEquals("Ambiguous fixture menu", 1, row.findObjects(By.desc("更多操作")).size());
                menu.click();
                text("从书架移除").click();
                text("取消");
                return;
            }
            row = row.getParent();
        }
        fail("Missing menu for " + FILE);
    }

    private void confirmRemoval() {
        text("移除").click();
        shelf(); // 先等待确认框关闭，再检查书架内容。
        assertTrue("Fixture still on shelf", device.wait(Until.gone(By.text(FILE)), TIMEOUT));
    }

    @Before public void startAtShelf() throws RemoteException {
        // 唤醒设备；安全锁屏必须由操作者解除，不能把锁屏误报成书架按钮缺失。
        device.wakeUp();
        KeyguardManager keyguard = app.getSystemService(KeyguardManager.class);
        if (keyguard.isKeyguardLocked() && !keyguard.isKeyguardSecure()) {
            device.pressMenu();
            device.waitForIdle();
        }
        assertFalse("设备仍处于锁屏状态，请手动解锁后重跑验收测试", keyguard.isKeyguardLocked());
        launch(new Intent(Intent.ACTION_MAIN));
        shelf();
        if (device.hasObject(By.text(FILE))) { removePrompt(); confirmRemoval(); }
    }

    @After public void closeActivity() { if (activity != null) activity.close(); }

    private void openView() {
        Uri uri = DocumentsContract.buildDocumentUri(app.getPackageName() + ".acceptance.documents", "fifteen-pages");
        launch(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        text("1 / 15");
    }

    private void backToShelf() {
        UiObject2 up = device.findObject(By.desc("返回书架"));
        if (up == null) up = text("返回书架");
        up.click();
        shelf();
    }

    @Test public void externalViewJumpFitResumeAndRemove() {
        openView();
        // 点击阅读器页码打开跳转对话框。
        text("1 / 15").click();
        get(By.clazz("android.widget.EditText")).setText("12");
        text("跳转").click();
        text("12 / 15");
        text("适合宽度").click();
        text("12 / 15");
        backToShelf();
        removePrompt();
        text("取消").click();
        text(FILE).click();
        text("12 / 15");
        text("适合宽度");
        backToShelf();
        removePrompt();
        confirmRemoval();
        // 重新导入来源文件，已清除的阅读进度不应恢复。
        openView();
        backToShelf();
        removePrompt();
        confirmRemoval();
    }

    private String openPicker() {
        text("打开 PDF").click();
        // 从实际窗口识别系统选择器，避免依赖包可见性查询。
        return get(By.pkg(Pattern.compile(".*\\.documentsui")).depth(0)).getApplicationPackage();
    }

    @Test public void cancelPickerReturnsToShelfWithoutFixture() {
        openPicker();
        device.pressBack();
        shelf();
        assertFalse(device.hasObject(By.text(FILE)));
    }

    private void selectFixture(String name) {
        String pkg = openPicker();
        BySelector file = By.pkg(pkg).text(name);
        // A restored directory/Recents may still be populating when DocumentsUI appears.
        if (device.wait(Until.hasObject(file), 2500)) {
            get(file).click();
            return;
        }
        BySelector roots = By.res(Pattern.compile(Pattern.quote(pkg) + ":id/(roots_list|roots_list_container|container_roots)"));
        BySelector fixtureRoot = By.text("Reflow fixtures").hasAncestor(roots);
        if (!device.hasObject(roots)) {
            get(By.clazz("android.widget.ImageButton").hasAncestor(By.res(pkg, "toolbar"))).click();
        }
        // The app-bar title may also be “Reflow fixtures”; only a row inside roots is navigable.
        clickFresh(fixtureRoot);
        clickFresh(file);
    }

    private void clickFresh(BySelector selector) {
        for (int i=0; i<4; i++) {
            device.waitForIdle();
            try { get(selector).click(); return; }
            catch (androidx.test.uiautomator.StaleObjectException e) { if (i == 3) throw e; }
        }
    }

    @Test public void wrongPasswordThenCancelDoesNotImport() {
        String locked = "reflow-acceptance-locked.pdf";
        selectFixture(locked);
        text("输入 PDF 打开密码");
        get(By.clazz("android.widget.EditText")).setText("invalid-test-password");
        text("打开").click();
        text("密码不正确，请重试");
        text("取消").click();
        shelf();
        assertFalse("Cancelled PDF must not appear on shelf", device.hasObject(By.text(locked)));
        // The next open must not reuse the rejected password or a stale request.
        selectFixture(locked);
        text("输入 PDF 打开密码");
        text("取消").click();
        shelf();
    }

    @Test public void pickSearchLocateAndCancelExport() {
        selectFixture(FILE);
        text("1 / 15");
        text("工具").click();
        text("文档工具").click();
        text("搜索").click();
        get(By.clazz("android.widget.EditText")).setText("12");
        text("搜索全文").click();
        text("找到 1 处");
        get(By.textStartsWith("第 12 页 · ")).click();
        text("12 / 15");
        text("工具").click();
        text("文件工具").click();
        text("PDF 文件工具");
        text("导出原件").click();
        get(By.pkg(Pattern.compile(".*\\.documentsui")).depth(0));
        device.pressBack();
        text("PDF 文件工具");
        assertFalse(device.hasObject(By.text("已导出 PDF 原件")));
        text("关闭").click();
        text("12 / 15");
        backToShelf();
        removePrompt();
        confirmRemoval();
    }

    @Test public void selectFixtureInSystemPicker() {
        selectFixture(FILE);
        text("1 / 15");
        backToShelf();
        removePrompt();
        confirmRemoval();
    }
}
