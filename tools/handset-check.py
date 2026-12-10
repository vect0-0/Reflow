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


def tap(n):
    x, y, r, b = map(int, re.findall(r'\d+', n.get('bounds')))
    shell('input', 'tap', str((x+r)//2), str((y+b)//2))
    time.sleep(.2)


def label(text):
    return find(lambda n: n.get('text') == text)


shell('am', 'start', '-W', '-n', package+'/.MainActivity', '-a', 'android.intent.action.VIEW', '-d', 'content://cn.yuegou.app.acceptance.documents/document/fifteen-pages', '-t', 'application/pdf')
label(fixture)
tap(find(lambda n: re.fullmatch(r'\d+ / 15', n.get('text', ''))))
tap(find(lambda n: n.get('class') == 'android.widget.EditText'))
shell('input', 'keyevent', 'KEYCODE_1', 'KEYCODE_2')
tap(label('跳转'))
label('12 / 15')
tap(label('适合宽度'))
label('12 / 15')
tap(label('返回书架'))
tap(label(fixture))
label('12 / 15')
def removal_prompt():
    tap(label('返回书架'))
    # 菜单必须来自测试书所在行；确认弹窗再次核对精确文件名再执行移除。
    row = list(map(int, re.findall(r'\d+', label(fixture).get('bounds'))))
    def same_row(n):
        bounds = list(map(int, re.findall(r'\d+', n.get('bounds'))))
        return n.get('content-desc') == '更多操作' and bounds[1] <= (row[1]+row[3])//2 <= bounds[3]
    tap(find(same_row))
    tap(label('从书架移除'))
    label(f'将移除《{fixture}》的本地副本、已保存的修改、阅读进度、书签和批注。这些记录不能从原件恢复；来源 PDF 不会被删除。')


removal_prompt()
tap(label('取消'))
tap(label(fixture))
label('12 / 15')
removal_prompt()
tap(label('移除'))
label('打开 PDF')
assert not any(n.get('text') == fixture for n in nodes())
print('PASS: 外部打开 → 第 12 页 → 适合宽度 → 续读 → 取消移除保留进度 → 确认移除测试书')
