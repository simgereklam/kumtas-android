/* Kumtas Android-only adapter. Injected at document start on trusted site origins. */
(function () {
  'use strict';
  if (!window.KumtasNativeBridge || window.__kumtasNativeSpeechReady) return;
  window.__kumtasNativeSpeechReady = true;
  var sessions = Object.create(null), sequence = 0;
  function Recognition() {
    this.id = String(++sequence);
    this.lang = 'tr-TR';
    this.continuous = false;
    this.interimResults = false;
    this.maxAlternatives = 3;
    this.onstart = null;
    this.onend = null;
    this.onresult = null;
    this.onerror = null;
    this.onspeechstart = null;
    this.onspeechend = null;
    this._active = false;
    sessions[this.id] = this;
  }
  Recognition.prototype.start = function () {
    if (this._active) throw new DOMException('Recognition already started', 'InvalidStateError');
    this._active = true;
    sessions[this.id] = this;
    window.KumtasNativeBridge.start(this.id, this.lang || 'tr-TR', this.interimResults, this.maxAlternatives || 3);
  };
  Recognition.prototype.stop = function () {
    if (this._active) window.KumtasNativeBridge.stop(this.id);
  };
  Recognition.prototype.abort = function () {
    if (this._active) window.KumtasNativeBridge.abort(this.id);
  };
  window.__kumtasNativeSpeechEvent = function (id, kind, values, isFinal) {
    var rec = sessions[id];
    if (!rec) return;
    var fn;
    if (kind === 'start') fn = rec.onstart;
    else if (kind === 'speechstart') fn = rec.onspeechstart;
    else if (kind === 'speechend') fn = rec.onspeechend;
    else if (kind === 'result') {
      var alternatives = (values || []).map(function (entry) {
        return {transcript: String(entry), confidence: 0.7};
      });
      if (!alternatives.length) return;
      alternatives.isFinal = !!isFinal;
      if (typeof rec.onresult === 'function') rec.onresult({resultIndex:0, results:[alternatives]});
      return;
    } else if (kind === 'error') {
      if (typeof rec.onerror === 'function') rec.onerror({error:String((values || [])[0] || 'audio-capture')});
      return;
    } else if (kind === 'end') {
      rec._active = false;
      delete sessions[id];
      fn = rec.onend;
    }
    if (typeof fn === 'function') fn.call(rec, {type:kind});
  };
  window.SpeechRecognition = Recognition;
  window.webkitSpeechRecognition = Recognition;
})();
