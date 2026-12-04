package br.com.action.cpmulticam;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(SaveFilePlugin.class);
        registerPlugin(RenderPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
