package com.videolab.app;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(VideoLabPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
