'use strict';
const host = window.PerchHost || { startCamera() {}, look() {}, watch() {}, lastCamera: () => '' };
const el = id => document.getElementById(id);

el('start').onclick = () => {
  el('start').textContent = 'Starting the camera…';
  setTimeout(() => { el('start').textContent = 'Use this phone as the camera'; }, 6000);
  host.startCamera();
};

window.onCameras = list => {
  el('looking').textContent = list.length ? 'On this Wi-Fi now:' : 'Looking for cameras on this Wi-Fi…';
  el('found').textContent = '';
  for (const c of list) {
    const li = document.createElement('li'), b = document.createElement('button'), n = document.createElement('b'), a = document.createElement('span');
    n.textContent = c.name;
    a.textContent = c.address;
    b.append(n, a);
    b.onclick = () => host.watch(c.address);
    li.append(b);
    el('found').append(li);
  }
};

el('addr').value = host.lastCamera();
el('by-hand').onsubmit = e => {
  e.preventDefault();
  let a = el('addr').value.trim().replace(/^https?:\/\//, '').replace(/\/.*$/, '');
  if (/^\d{1,3}(\.\d{1,3}){3}$/.test(a)) a += ':8080';
  if (/^\d{1,3}(\.\d{1,3}){3}:\d{2,5}$/.test(a)) { el('wrong').textContent = ''; host.watch(a); }
  else el('wrong').textContent = "Type the address shown on the camera phone's screen.";
};
host.look();
