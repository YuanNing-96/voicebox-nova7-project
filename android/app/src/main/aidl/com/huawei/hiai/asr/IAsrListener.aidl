package com.huawei.hiai.asr;

import android.os.Bundle;

interface IAsrListener {
    void onInit(in Bundle params);
    void onRecordStart();
    void onBeginningOfSpeech();
    void onRmsChanged(float rmsdB);
    void onBufferReceived(in byte[] buffer);
    void onEndOfSpeech();
    void onRecordEnd();
    void onError(int error);
    void onResults(in Bundle results);
    void onPartialResults(in Bundle results);
    void onEnd();
    void onEvent(int eventType, in Bundle params);
    void onLexiconUpdated(String key, int errorCode);
    void onSubText(in Bundle params);
    void onUpdateParams(in Bundle params);
}
