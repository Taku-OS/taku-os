// Translate only the static shell at build time. Keep the signed OS import template byte-identical.
export function englishPage(page) {
  const labels = {
    'lang="zh-CN"':'lang="en"',
    '@@TITLE@@ · 口袋娃娃机':'Claw Club',
    '@@TITLE@@':'Claw Club',
    '选中喜欢的表情玩偶，按下爪印抓取，再把自己的成绩分享给朋友。':'Pick a toy, press the paw button and challenge a friend.',
    '@@COUNT@@ 个表情变成了 3D 玩偶，来抓一只吧！':'See your stickers as 3D toys. Can you catch them all?',
    '切换音效':'Toggle sound', '音效':'Sound', '我的收藏':'My collection',
    '分享娃娃机':'Share Claw Club', '分享':'Share',
    '三维娃娃机。轻点想抓的玩偶，或使用方向键移动。按空格抓取。':'Tap a toy or use the arrow keys to aim. Press Space to grab.',
    '玩偶入场中…':'Loading toys…', '控制摇杆，按住并拖动':'Drag the joystick to aim',
    '轻点娃娃或拖动摇杆，按红键抓取':'Tap a toy or drag to aim. Press the red button!',
    '抓取':'Grab', '关闭':'Close'
  }
  for (const [original, english] of Object.entries(labels)) {
    if (!page.includes(original)) throw Error('Missing game label: '+original)
    page=page.replaceAll(original,english)
  }
  if (/\p{Script=Han}/u.test(page)) throw Error('Untranslated game label')
  return page
}
