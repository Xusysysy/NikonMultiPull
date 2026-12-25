'use strict';
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('nmp', {
  getState: () => ipcRenderer.invoke('state:get'),
  addManual: (host, port, name) => ipcRenderer.invoke('camera:addManual', { host, port, name }),
  scan: () => ipcRenderer.invoke('camera:scan'),
  pair: (cameraId, pin) => ipcRenderer.invoke('camera:pair', { cameraId, pin }),
  setAutoPull: (cameraId, enabled) => ipcRenderer.invoke('camera:setAutoPull', { cameraId, enabled }),
  removeCamera: (cameraId) => ipcRenderer.invoke('camera:remove', { cameraId }),
  retryRecord: (dedupeKey) => ipcRenderer.invoke('record:retry', { dedupeKey }),
  updateSettings: (patch) => ipcRenderer.invoke('settings:update', patch),
  chooseDir: () => ipcRenderer.invoke('settings:chooseDir'),
  exportLogs: () => ipcRenderer.invoke('logs:export'),
  openSaveDir: () => ipcRenderer.invoke('app:openSaveDir'),
  notify: (title, body) => ipcRenderer.invoke('app:notify', { title, body }),
  fakeStart: (count, pin, size) => ipcRenderer.invoke('fake:start', { count, pin, size }),
  fakeStop: () => ipcRenderer.invoke('fake:stop'),
  fakeShoot: (count) => ipcRenderer.invoke('fake:shoot', { count }),
  onState: (cb) => ipcRenderer.on('state:changed', (_e, s) => cb(s)),
  onLog: (cb) => ipcRenderer.on('log', (_e, l) => cb(l)),
  onEvent: (cb) => ipcRenderer.on('ptp:event', (_e, ev) => cb(ev)),
  onProgress: (cb) => ipcRenderer.on('transfer:progress', (_e, p) => cb(p)),
});
