using System.Text.Json.Nodes;
using System.Windows;
using Hopa.Windows.Ui.Dialogs;
using Hopa.Windows.Host;
using Hopa.Windows.Integrations.LocalModels;
using Hopa.Windows.Storage;

namespace Hopa.Windows.Ui.Shell;

public partial class MainWindow : Window
{
    private async Task ConnectAsync()
    {
        connecting ??= ConnectCoreAsync();
        await connecting;
    }

    private async Task ConnectCoreAsync()
    {
        try
        {
            var started = new EngineSession();
            started.Log += line => Log($"sidecar: {line}");
            started.DeviceRequested += OnDeviceRequested;
            started.BrowserRequested += OnBrowserRequested;
            started.ApprovalRequested += OnApprovalRequested;
            started.SessionUpdated += message =>
            {
                var token = message["token"]?.GetValue<string>() ?? "";
                var refresh = message["refresh"]?.GetValue<string>() ?? "";
                if (token.Length > 0)
                {
                    CredentialStore.Write("hopa.bridge.token", token);
                    CredentialStore.Write("hopa.bridge.refresh", refresh);
                    Log("bridge session rotated; the host stored the new pair");
                }
            };
            started.StepReceived += message =>
            {
                var index = message["index"]?.GetValue<int>() ?? 0;
                var action = message["action"]?.GetValue<string>() ?? "?";
                var tier = message["tier"]?.GetValue<string>() ?? "";
                var executed = message["executed"]?.GetValue<bool>() == true;
                Log($"step {index}: {action} tier={tier} executed={executed}");
                Dispatcher.BeginInvoke(() => NoteWorkingStep($"{action} (step {index})"));
            };
            started.GatewayStateChanged += gateway => Dispatcher.BeginInvoke(() =>
            {
                client?.SendGatewayState(gateway.Paired, gateway.HasPhone);
                Log($"gateway: {gateway.Status}; phone={(gateway.HasPhone ? "online" : "offline")}");
            });
            started.TaskReceived += message => Dispatcher.BeginInvoke(() =>
                Log($"gateway task: {(message["body"] as JsonObject)?["goal"]?.GetValue<string>() ?? message["task"]?.GetValue<string>()}"));

            session = started;
            client = started.Client;
            chatController = new ChatController(started.Client, Chat.Model, Sidebar.Model);
            chatController.MessagesChanged += Chat.ScrollToEnd;
            started.Start();

            StatusText.Text = "Ready";
            UpdateBridgeStatus();
            await RefreshAsync();
            await ApplySettingsAsync();
        }
        catch (Exception error)
        {
            Chat.Model.ShowError(error.Message);
            StatusText.Text = error.Message;
            Log($"error: {error.Message}");
        }
    }

    private void UpdateBridgeStatus()
    {
        var settings = new SettingsStore().Load();
        var live = settings.BridgeUrl.Length > 0;
        Rail.Model.ShowBridge(live);
        Sidebar.Model.BridgeMissing = !live;
        var useBridge = settings.UseBridge;
        Chat.Model.SetTarget(live, useBridge);
        SubtitleText.Text = live ? "HOPA · Running on this laptop" : "Running on this laptop";
    }

    private async Task OpenSettingsAsync()
    {
        var dialog = new SettingsWindow(client, device) { Owner = this };
        if (dialog.ShowDialog() == true)
        {
            ApplyProfile();
            await ApplySettingsAsync();
            if (session != null)
            {
                await session.RestartGatewayAsync();
            }

            StatusText.Text = "Settings saved";
        }
    }

    private async Task ApplySettingsAsync()
    {
        if (client == null)
        {
            return;
        }

        try
        {
            var settings = new SettingsStore().Load();
            var modelKey = CredentialStore.Read("hopa.model.key");
            // Captured before the local block rewrites the endpoint fields: the
            // API choice is what consent-based fallback falls back to.
            var apiBaseUrl = settings.ModelBaseUrl;
            var apiModelName = settings.ModelName;
            var apiKey = modelKey;
            if (string.Equals(settings.ModelProvider, "on-device", StringComparison.OrdinalIgnoreCase))
            {
                localModel ??= new LocalModelRuntime();
                var endpoint = await localModel.StartAsync(settings.LocalModelPath);
                // The sidecar reaches the loopback server through its local
                // engine, so the receipt still says on-device: no cloud, no
                // separate LAN endpoint a person did not choose.
                settings.ModelBaseUrl = endpoint;
                settings.ModelName = "local";
                // The bundled Qwen3 build has no vision projector; sending a
                // frame makes llama-server reject the request with HTTP 500.
                settings.Vision = false;
                modelKey = "local";
                Log("local model: llama.cpp server ready on loopback");
            }
            else
            {
                localModel?.Stop();
            }

            await client.ConfigureAsync(
                settings,
                CredentialStore.Read("hopa.bridge.token"),
                modelKey,
                fallbackBaseUrl: settings.CloudFallback ? apiBaseUrl : "",
                fallbackModelName: settings.CloudFallback ? apiModelName : "",
                fallbackModelKey: settings.CloudFallback ? apiKey : "");
        }
        catch (Exception error)
        {
            StatusText.Text = error.Message;
            Log($"error: {error.Message}");
        }
    }
}
