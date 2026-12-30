package com.huawei.hiai.asr;

import android.content.Intent;
import android.os.Bundle;
import com.huawei.hiai.asr.IAsrListener;

interface IAsrService {
    void init(in Intent intent, in IAsrListener listener);
    void startListening(in Intent intent, in IAsrListener listener);
    void writePcm(in byte[] pcm, int length, in IAsrListener listener);
    void updateLexicon(in Intent intent, in IAsrListener listener);
    void stopListening(in IAsrListener listener);
    void cancel(in IAsrListener listener);
    void destroy(in IAsrListener listener);
    boolean checkServerVersion(int version);
    void startVoiceDetect(in Intent intent, in IAsrListener listener);
    void cancelVoiceDetect(in IAsrListener listener);
    void finalDestroy();
    void setParameter(in Intent intent, in IAsrListener listener);
    void stopListeningWithIntent(in Intent intent, in IAsrListener listener);
    void updateParams(in Intent intent, in IAsrListener listener);
}
