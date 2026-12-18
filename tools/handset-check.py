"""在已连接的唯一 USB 真机验证专用测试书的页码、跳转和续读；不操作其他应用。"""
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

adb = str(Path(os.environ['ANDROID_HOME']) / 'platform-tools/adb')
package = 'cn.yuegou.app'
fixture = 'reflow-acceptance-15.pdf'


def shell(*args):
    return subprocess.check_output([adb, '-d', 'shell', *args], timeout=15)


def nodes():
    # 每次采样先核对前台包名，结果只在内存中处理，不记录手机屏幕或其他文件名。
    focus = shell('dumpsys', 'window').decode(errors='replace').splitlines()
    current = next((line for line in focus if 'mCurrentFocus' in line), '')
    owned_popup = ('弹出式窗口' in current or 'PopupWindow' in current) and any(
        'mFocusedApp=' in line and package + '/' in line for line in focus)
    assert package + '/' in current or owned_popup
    path = '/data/local/tmp/reflow-qa-ui.xml'
    shell('uiautomator', 'dump', path)
    try:
        root = ET.fromstring(shell('cat', path))
        return [n for n in root.iter('node') if n.get('package') == package]
    finally:
        shell('rm', '-f', path)


def find(predicate):
    for _ in range(3):
        for n in nodes():
            if predicate(n):
                return n
    raise AssertionError('未找到预期的阅构控件')


def tap(n, hold=False):
    x, y, r, b = map(int, re.findall(r'\d+', n.get('bounds')))
    px, py = str((x+r)//2), str((y+b)//2)
    if hold:
        shell('input', 'swipe', px, py, px, py, '800')
    else:
        shell('input', 'tap', px, py)
    time.sleep(.2)


def label(text):
    return find(lambda n: n.get('text') == text)


def action(text):
    return find(lambda n: n.get('content-desc') == text)


def show_tools(expected=None):
    current = nodes()
    if not any(n.get('content-desc') == '阅读设置' for n in current):
        # A blank margin tap on this dedicated fixture reveals the immersive controls.
        reader = max(current, key=lambda n: area(n))
        x, y, r, b = map(int, re.findall(r'\d+', reader.get('bounds')))
        shell('input', 'tap', str(x + (r-x)*4//5), str((y+b)//2))
    label(fixture)
    return find(lambda n: (n.get('content-desc') == expected if expected
                           else re.fullmatch(r'\d+ / 15', n.get('content-desc', ''))))


def area(n):
    x, y, r, b = map(int, re.findall(r'\d+', n.get('bounds')))
    return (r-x)*(b-y)


shell('am', 'start', '-W', '-n', package+'/.MainActivity', '-a', 'android.intent.action.VIEW', '-d', 'content://cn.yuegou.app.acceptance.documents/document/fifteen-pages', '-t', 'application/pdf')
tap(show_tools())
tap(label('跳转到页码'))
tap(find(lambda n: n.get('class') == 'android.widget.EditText'))
shell('input', 'keyevent', 'KEYCODE_1', 'KEYCODE_2')
tap(label('跳转'))
show_tools('12 / 15')
tap(action('阅读设置'))
tap(label('适合宽度'))
tap(label('完成'))
show_tools('12 / 15')
tap(action('返回书架'))
tap(action('继续阅读：' + fixture))


def removal_prompt():
    show_tools('12 / 15')
    tap(action('返回书架'))
    # 仅选取以夹具文件名标识的菜单，确认弹窗再核对文件名。
    tap(action('继续阅读：' + fixture), hold=True)
    tap(label('从书架移除'))
    label('从书架移除？')
    label(fixture)
    label('来源文件和独立导出的文件会保留。')


removal_prompt()
tap(label('取消'))
tap(action('继续阅读：' + fixture))
removal_prompt()
tap(label('确认移除'))
action('添加资料')
assert not any(n.get('text') == fixture for n in nodes())
print('PASS: 外部打开 → 第 12 页 → 适合宽度 → 续读 → 取消移除保留进度 → 确认移除测试书')
