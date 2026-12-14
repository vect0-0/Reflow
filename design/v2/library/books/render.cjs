// Run with Node, playwright-core, Chrome and PingFang SC installed.
const { chromium } = require('playwright-core');
const fs = require('node:fs');
const path = require('node:path');

function paint() {
  const page = document.createElement('canvas');
  page.width = 600;
  page.height = 840;
  const c = page.getContext('2d');
  const ivory = '#fff6dc';
  const tau = Math.PI * 2;
  let seed = 1214;
  const random = () => (seed = Math.imul(16807, seed) >>> 0) / 2 ** 32;
  function disk(x, y, r, color) {
    c.fillStyle = color;
    c.beginPath();
    c.arc(x, y, r, 0, tau);
    c.fill();
  }
  function begin(color, titles, size, subtitle, accent) {
    c.fillStyle = color;
    c.fillRect(0, 0, 600, 840);
    c.font = '700 ' + size + 'px "PingFang SC", "Noto Sans CJK SC", sans-serif';
    c.fillStyle = c.strokeStyle = ivory;
    c.lineWidth = 1.8;
    for (const [i, title] of titles.entries()) {
      const y = 55 + size * (.84 + i * 1.09);
      c.fillText(title, 45, y);
      c.strokeText(title, 45, y);
    }
    c.fillStyle = accent;
    c.font = '600 24px "Helvetica Neue", Arial, sans-serif';
    c.fillText(subtitle, 49, 105 + size * titles.length);
  }
  function vectors() {
    begin('#004749', ['向量检索', '系统设计'], 104, 'Vector Search System Design', '#ffe099');
    const y = (x, t) => 604 + 128 * Math.sin(x / 114 - 1.15 + 4.9 * t)
      + 44 * Math.cos(x / 70 - 3 * t) + 168 * (t - .5) - x * .12;
    for (let k = 0; k < 67; k++) {
      const t = k / 66;
      const color = k < 20 ? '#ffe098' : '#99ffdc';
      c.strokeStyle = color;
      c.lineWidth = k % 10 ? 1 : 2;
      c.globalAlpha = k % 10 ? .54 : .95;
      c.beginPath();
      for (let x = -4; x < 605; x += 2) c.lineTo(x, y(x, t));
      c.stroke();
      for (let i = 0; i < 24; i++) {
        const x = random() * 600;
        disk(x, y(x, t) + (random() - .5) * 64, random() * 2, color);
      }
    }
    c.globalAlpha = 1;
    for (let i = 0; i < 34; i++) {
      const x = 600 * random();
      disk(x, y(x, random()), 2 + random() * 4, i % 2 ? ivory : '#ffce71');
    }
  }
  function layers() {
    const navy = '#061f62';
    begin('#123fc1', ['深度学习'], 106, 'Deep Learning', ivory);
    for (const [i, fill] of [navy, ivory, '#ffc834', '#fc482f', ivory].entries()) {
      c.save();
      c.translate(300, 651 - i * 71);
      c.transform(.84, -.46, .84, .46, 0, 0);
      c.fillStyle = fill;
      c.fillRect(-154, -154, 308, 308);
      if (i === 4) {
        disk(0, 0, 124, navy);
        disk(0, 0, 87, '#fc482f');
        disk(0, 0, 51, '#ffc834');
        disk(0, 0, 17, navy);
      } else {
        for (let n = 0; n < 8; n++) {
          const shade = i === 0 ? ivory : navy;
          const pos = 18 + n * 38;
          disk(-154 + pos, 132, 5.5, shade);
          if (n > 0) disk(-132, 154 - pos, 5.5, shade);
        }
      }
      c.restore();
    }
  }
  function networks() {
    begin('#c63a22', ['计算机网络'], 86, 'Computer Networks', '#ffdd91');
    // Project a Fibonacci sphere. Render distant links before foreground routes.
    const vertices = Array.from({length: 268}, (_, i) => {
      const z = 2 * i / 267 - 1;
      const r = Math.sqrt(1 - z * z);
      const a = 2.399963 * i;
      return [r * Math.cos(a), r * Math.sin(a), z];
    });
    c.save();
    c.translate(334, 589);
    c.scale(313, 313);
    for (const [i, [x, y, z]] of vertices.entries()) {
      for (const [u, v, w] of vertices.slice(i + 1)) {
        if (Math.hypot(x - u, y - v, z - w) > .269) continue;
        c.strokeStyle = z < 0 ? '#88281380' : '#ffdf9ec4';
        c.lineWidth = (1 + z * .6) / 310;
        c.beginPath();
        c.moveTo(x, y);
        c.lineTo(u, v);
        c.stroke();
      }
      disk(x, y, z < 0 ? .006 : .011, z < 0 ? '#9e2717' : ivory);
    }
    const routes = [208, 198, 266, 214, 217, 249, 234, 208, 266, 249, 181];
    c.lineWidth = .008;
    c.strokeStyle = '#ffe099';
    routes.slice(1).forEach((end, i) => {
      const [x, y] = vertices[routes[i]];
      const [u, v] = vertices[end];
      c.beginPath();
      c.moveTo(x, y);
      c.quadraticCurveTo((x + u) / 2 + (v - y) * .38, (y + v) / 2 - (u - x) * .38, u, v);
      c.stroke();
    });
    for (const n of new Set(routes)) {
      const [x, y] = vertices[n];
      disk(x, y, .056, ivory);
      disk(x, y, .036, '#932218');
      disk(x, y, .022, '#ffde75');
    }
    c.restore();
  }
  return [vectors, layers, networks].map(draw => {
    draw();
    return page.toDataURL('image/webp', .94).split(',')[1];
  });
}

(async () => {
  const browser = await chromium.launch({channel: 'chrome'});
  try {
    const page = await browser.newPage();
    const covers = await page.evaluate(paint);
    covers.forEach((data, i) => fs.writeFileSync(path.join(__dirname, i + 1 + '.webp'), Buffer.from(data, 'base64')));
  } finally {
    await browser.close();
  }
})();
