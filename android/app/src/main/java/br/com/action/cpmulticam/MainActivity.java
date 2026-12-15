package br.com.action.cpmulticam;

import android.os.Bundle;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebViewClient;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(SaveFilePlugin.class);
        registerPlugin(RenderPlugin.class);
        registerPlugin(BackgroundPlugin.class);
        super.onCreate(savedInstanceState);
        // se o app fechar por erro, guarda o motivo para mostrar na próxima abertura
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try (java.io.PrintWriter w = new java.io.PrintWriter(new java.io.File(getFilesDir(), "last_crash.txt"), "UTF-8")) {
                w.println("[" + t.getName() + "] " + e);
                e.printStackTrace(w);
            } catch (Throwable ignored) {}
            if (prev != null) prev.uncaughtException(t, e);
        });
        // arquivos do projeto (vídeos, áudios, vinhetas) servidos direto do original, com Range
        bridge.setWebViewClient(new BridgeWebViewClient(bridge) {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (MediaServer.handles(request)) return MediaServer.serve(MainActivity.this, request);
                return super.shouldInterceptRequest(view, request);
            }
        });
        // Android 13+: pede para mostrar a notificação de progresso (o trabalho continua mesmo se negar)
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, 41);
        }
    }
}
