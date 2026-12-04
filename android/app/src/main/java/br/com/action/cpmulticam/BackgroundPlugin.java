package br.com.action.cpmulticam;

import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/** Liga e desliga o serviço em primeiro plano para os trabalhos feitos na página (análise e sincronização). */
@CapacitorPlugin(name = "Background")
public class BackgroundPlugin extends Plugin {
  @PluginMethod
  public void begin(PluginCall call) {
    WorkService.begin(getContext(), call.getString("key", "pagina"), call.getString("title", "Multicam mobile"), call.getString("text", ""), call.getInt("progress", -1));
    call.resolve();
  }

  @PluginMethod
  public void update(PluginCall call) {
    WorkService.update(getContext(), call.getString("title", "Multicam mobile"), call.getString("text", ""), call.getInt("progress", -1));
    call.resolve();
  }

  @PluginMethod
  public void end(PluginCall call) {
    WorkService.end(getContext(), call.getString("key", "pagina"));
    call.resolve();
  }
}
