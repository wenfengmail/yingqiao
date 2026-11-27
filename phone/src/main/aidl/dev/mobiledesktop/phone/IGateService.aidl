package dev.mobiledesktop.phone;

import android.os.Bundle;
import android.view.Surface;

interface IGateService {
    void destroy() = 16777114;
    void attach(in IBinder owner) = 0;
    Bundle start(in Surface output, boolean decorations, String tvHost, String tvPair, String appPolicy, boolean audio, boolean fullMode) = 1;
    Bundle runChecks(String generation) = 2;
    Bundle snapshot(String generation) = 3;
    Bundle tap(String generation, int x, int y) = 4;
    Bundle stop(String generation) = 5;
    Bundle desktop(String generation, int command, int argument) = 6;
    void pad(String generation, int action, int x, int y) = 7;
    Bundle sessionState(String generation) = 8;
}
