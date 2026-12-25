'use strict';
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('nmp', {
  getState: () => ipcRenderer.invoke('state:get'),
  scan: () => ipcRenderer.invoke('camera:scan'),
  addManual: (host, port, name) => ipcRenderer.invoke('camera:addManual', { host, port, name }),
  pair: (cameraId) => ipcRenderer.invoke('camera:pair', { cameraId }),
  removeCamera: (cameraId) => ipcRenderer.invoke('camera:remove', { cameraId }),
  updateSettings: (patch) => ipcRenderer.invoke('settings:update', patch),
  chooseDir: () => ipcRenderer.invoke('settings:chooseDir'),
  openSaveDir: () => ipcRenderer.invoke('app:openSaveDir'),
  notify: (title, body) => ipcRenderer.invoke('app:notify', { title, body }),
  fakeStart: (count, pin, size) => ipcRenderer.invoke('fake:start', { count, pin, size }),
  fakeStop: () => ipcRenderer.invoke('fake:stop'),
  fakeShoot: (count) => ipcRenderer.invoke('fake:shoot', { count }),
  onState: (cb) => ipcRenderer.on('state:changed', (_e, s) => cb(s)),
  onLog: (cb) => ipcRenderer.on('log', (_e, l) => cb(l)),
});
