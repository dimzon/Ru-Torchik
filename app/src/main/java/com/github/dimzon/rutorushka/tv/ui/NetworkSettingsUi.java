package com.github.dimzon.rutorushka.tv.ui;

import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.View;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.FileProvider;

import com.github.dimzon.rutorushka.tv.BuildConfig;
import com.github.dimzon.rutorushka.tv.R;
import com.github.dimzon.rutorushka.tv.data.CrashReporter;
import com.github.dimzon.rutorushka.tv.data.DiagnosticLog;
import com.github.dimzon.rutorushka.tv.data.MirrorProber;
import com.github.dimzon.rutorushka.tv.data.NetworkClient;
import com.github.dimzon.rutorushka.tv.data.NetworkSettings;
import com.github.dimzon.rutorushka.tv.databinding.DialogSettingsBinding;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Binds the single-page DNS, proxy, TLS, mirror and diagnostics settings UI. */
final class NetworkSettingsUi {
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean DIAGNOSING = new AtomicBoolean(false);
    private static final AtomicBoolean SENDING_REPORT = new AtomicBoolean(false);
    private static volatile DiagnosticLog lastLog;
    private static volatile boolean lastSuccess;
    private static volatile String lastVerdict = "";
    private static volatile String lastDetails = "";

    interface ChoiceAction {
        void run(int which);
    }

    private NetworkSettingsUi() {
    }

    static void bind(MainFragment fragment, DialogSettingsBinding binding,
                     Runnable onApplied) {
        Context context = fragment.requireContext();
        NetworkSettings.Config config = NetworkSettings.load(context);
        binding.settingsMirrorValue.setChoice(R.string.preferred_mirror,
                mirrorLabel(context, config.preferredMirror));
        binding.settingsMirrorValue.setTag(config.preferredMirror);
        binding.settingsDnsValue.setChoice(R.string.dns_title,
                dnsLabel(context, config.dnsProvider));
        binding.settingsDnsValue.setTag(config.dnsProvider.name());
        setText(binding.settingsCustomDnsPrimary, config.customDnsPrimary);
        setText(binding.settingsCustomDnsSecondary, config.customDnsSecondary);
        binding.settingsProxyTypeValue.setChoice(R.string.proxy_type,
                proxyTypeLabel(context, config.proxyType));
        binding.settingsProxyTypeValue.setTag(config.proxyType.name());
        setText(binding.settingsProxyHost, config.proxyHost);
        setText(binding.settingsProxyPort, String.valueOf(config.proxyPort));
        setText(binding.settingsProxyUsername, config.proxyUsername);
        setText(binding.settingsProxyPassword, config.proxyPassword);
        binding.settingsTlsTrustAll.setChecked(config.trustAllTls);
        renderCustomDns(binding, config.dnsProvider);
        renderProxyFields(binding);
        renderMirrorField(binding);

        binding.settingsMirrorValue.setOnClickListener(v -> showMirrorChoice(fragment, binding));
        binding.settingsDnsValue.setOnClickListener(v -> showDnsChoice(fragment, binding));
        binding.settingsProxyTypeValue.setOnClickListener(v -> showProxyTypeChoice(fragment, binding));
        binding.settingsNetworkApply.setOnClickListener(v -> {
            NetworkSettings.Config candidate = read(binding);
            NetworkSettings.ValidationError error = NetworkSettings.validate(candidate);
            if (error != null) {
                UiToast.show(context, context.getString(error.messageRes),
                        android.widget.Toast.LENGTH_LONG);
                return;
            }
            NetworkSettings.save(context, candidate);
            NetworkClient.getInstance(context).reload();
            onApplied.run();
            binding.settingsNetworkStatus.setText(R.string.network_settings_saved);
            UiToast.show(context, context.getString(R.string.network_settings_saved),
                    android.widget.Toast.LENGTH_SHORT);
        });
        binding.settingsNetworkDiagnose.setOnClickListener(v -> diagnose(fragment, binding));
        binding.settingsNetworkReportSend.setOnClickListener(
                v -> requestReportSend(fragment, binding));
        binding.settingsNetworkReportExport.setOnClickListener(
                v -> requestReportExport(fragment, binding));
        renderDiagnosticsState(fragment, binding);
    }

    private static void renderDiagnosticsState(MainFragment fragment,
                                               DialogSettingsBinding binding) {
        DiagnosticLog log = lastLog;
        boolean hasLog = log != null;
        binding.settingsNetworkVerdict.setVisibility(hasLog ? View.VISIBLE : View.GONE);
        binding.settingsNetworkReportRow.setVisibility(hasLog ? View.VISIBLE : View.GONE);
        if (hasLog) {
            binding.settingsNetworkVerdict.setText(lastVerdict);
            binding.settingsNetworkVerdict.setTextColor(binding.getRoot().getContext().getColor(
                    lastSuccess ? R.color.seed : R.color.leech));
            binding.settingsNetworkStatus.setText(lastDetails);
        }
        binding.settingsNetworkReportSend.setEnabled(!SENDING_REPORT.get());
        binding.settingsNetworkReportSend.setAlpha(SENDING_REPORT.get() ? 0.6f : 1.0f);
        fragment.refreshSettingsFocusTargets();
    }

    private static void showMirrorChoice(MainFragment fragment,
                                         DialogSettingsBinding binding) {
        List<String> values = NetworkSettings.mirrors(fragment.requireContext());
        List<Object> labels = new ArrayList<>();
        for (String value : values) {
            labels.add(mirrorLabel(fragment.requireContext(), value));
        }
        String current = binding.settingsMirrorValue.getTag().toString();
        int selected = Math.max(0, values.indexOf(current));
        showChoice(fragment, R.string.preferred_mirror, labels, selected, which -> {
            binding.settingsMirrorValue.setChoice(R.string.preferred_mirror, labels.get(which));
            binding.settingsMirrorValue.setTag(values.get(which));
        });
    }

    private static void showDnsChoice(MainFragment fragment,
                                      DialogSettingsBinding binding) {
        NetworkSettings.DnsProvider[] values = NetworkSettings.DnsProvider.values();
        List<Object> labels = new ArrayList<>();
        for (NetworkSettings.DnsProvider value : values) {
            labels.add(dnsLabel(fragment.requireContext(), value));
        }
        int selected = indexOf(values, NetworkSettings.DnsProvider.valueOf(
                binding.settingsDnsValue.getTag().toString()));
        showChoice(fragment, R.string.dns_title, labels, selected, which -> {
            binding.settingsDnsValue.setChoice(R.string.dns_title, labels.get(which));
            binding.settingsDnsValue.setTag(values[which].name());
            renderCustomDns(binding, values[which]);
        });
    }

    private static void showProxyTypeChoice(MainFragment fragment,
                                            DialogSettingsBinding binding) {
        NetworkSettings.ProxyType[] values = NetworkSettings.ProxyType.values();
        List<Object> labels = new ArrayList<>();
        for (NetworkSettings.ProxyType value : values) {
            labels.add(proxyTypeLabel(fragment.requireContext(), value));
        }
        NetworkSettings.ProxyType current = NetworkSettings.ProxyType.valueOf(
                binding.settingsProxyTypeValue.getTag().toString());
        int selected = indexOf(values, current);
        showChoice(fragment, R.string.proxy_type, labels, selected, which -> {
            binding.settingsProxyTypeValue.setChoice(R.string.proxy_type, labels.get(which));
            binding.settingsProxyTypeValue.setTag(values[which].name());
            renderProxyFields(binding);
            renderMirrorField(binding);
        });
    }

    static void showChoice(MainFragment fragment, int titleRes,
                           List<Object> labels, int selected, ChoiceAction action) {
        ChoiceDialog.show(fragment, titleRes, labels, selected, action::run);
    }

    private static NetworkSettings.Config read(DialogSettingsBinding binding) {
        NetworkSettings.Config base = NetworkSettings.load(binding.getRoot().getContext());
        int port;
        try {
            port = Integer.parseInt(text(binding.settingsProxyPort));
        } catch (NumberFormatException exception) {
            port = 0;
        }
        return base.toBuilder()
                .preferredMirror(binding.settingsMirrorValue.getTag().toString())
                .dnsProvider(NetworkSettings.DnsProvider.valueOf(
                        binding.settingsDnsValue.getTag().toString()))
                .customDnsPrimary(text(binding.settingsCustomDnsPrimary))
                .customDnsSecondary(text(binding.settingsCustomDnsSecondary))
                .proxyType(NetworkSettings.ProxyType.valueOf(
                        binding.settingsProxyTypeValue.getTag().toString()))
                .proxyHost(text(binding.settingsProxyHost))
                .proxyPort(port)
                .proxyUsername(text(binding.settingsProxyUsername))
                .proxyPassword(text(binding.settingsProxyPassword))
                .trustAllTls(binding.settingsTlsTrustAll.isChecked())
                .build();
    }

    private static void diagnose(MainFragment fragment, DialogSettingsBinding binding) {
        Context context = fragment.requireContext();
        NetworkSettings.Config candidate = read(binding);
        NetworkSettings.ValidationError error = NetworkSettings.validate(candidate);
        if (error != null) {
            UiToast.show(context, context.getString(error.messageRes),
                    android.widget.Toast.LENGTH_LONG);
            return;
        }
        if (!DIAGNOSING.compareAndSet(false, true)) {
            return;
        }
        final DiagnosticLog log = new DiagnosticLog(context,
                context.getString(R.string.network_diagnostics_log_title));
        log.line(candidate.proxyType == NetworkSettings.ProxyType.OFF
                ? "source: automatic mirror probe with the applied network client"
                : "source: candidate settings (not applied yet)");
        lastLog = null;
        lastSuccess = false;
        lastVerdict = "";
        lastDetails = "";
        binding.settingsNetworkDiagnose.setAlpha(0.6f);
        binding.settingsNetworkStatus.setText(R.string.network_diagnostics_running);
        renderDiagnosticsState(fragment, binding);
        EXECUTOR.execute(() -> {
            List<NetworkClient.DiagnosticResult> results;
            try {
                if (candidate.proxyType == NetworkSettings.ProxyType.OFF) {
                    results = autoProbeResult(context, log);
                } else {
                    results = NetworkClient.getInstance(context)
                            .diagnose(candidate, log::line);
                }
            } catch (Throwable throwable) {
                log.throwable("diagnostics crashed", throwable);
                results = java.util.Collections.singletonList(
                        new NetworkClient.DiagnosticResult(
                                context.getString(R.string.network_diagnostics_result),
                                false, throwable.getClass().getSimpleName()));
            }
            int successful = 0;
            for (NetworkClient.DiagnosticResult result : results) {
                if (result.success) {
                    successful++;
                }
            }
            boolean success = successful > 0;
            String verdict = context.getString(
                    success ? R.string.network_diag_verdict_success
                            : R.string.network_diag_verdict_failure,
                    successful, results.size());
            String details = buildDetails(context, results);
            log.line("result: " + (success ? "SUCCESS" : "FAILURE")
                    + " (" + successful + "/" + results.size() + ")");
            log.line("verdict: " + verdict);

            lastLog = log;
            lastSuccess = success;
            lastVerdict = verdict;
            lastDetails = details;

            android.app.Activity activity = fragment.getActivity();
            if (activity == null) {
                DIAGNOSING.set(false);
                return;
            }
            activity.runOnUiThread(() -> {
                DIAGNOSING.set(false);
                binding.settingsNetworkDiagnose.setAlpha(1.0f);
                if (!fragment.isAdded()) {
                    return;
                }
                renderDiagnosticsState(fragment, binding);
                UiToast.show(context, verdict, android.widget.Toast.LENGTH_LONG);
            });
        });
    }

    private static String buildDetails(Context context,
                                       List<NetworkClient.DiagnosticResult> results) {
        StringBuilder status = new StringBuilder();
        for (NetworkClient.DiagnosticResult result : results) {
            if (status.length() > 0) {
                status.append('\n');
            }
            status.append(result.label).append(": ")
                    .append(context.getString(result.success
                            ? R.string.diag_status_ok : R.string.diag_status_fail))
                    .append(" — ").append(result.detail);
        }
        return status.toString();
    }

    private static List<NetworkClient.DiagnosticResult> autoProbeResult(Context context,
                                                                       DiagnosticLog log) {
        log.line("automatic mirror probe: proxy is off");
        NetworkClient client = NetworkClient.getInstance(context);
        com.github.dimzon.rutorushka.tv.data.RutorParser.resetSourceSelection();
        try {
            MirrorProber.Choice choice = new MirrorProber(client, log::line).probe();
            String label = context.getString(R.string.network_diagnostics_result);
            if (choice == null) {
                log.line("automatic mirror probe: no working mirror");
                return java.util.Collections.singletonList(
                        new NetworkClient.DiagnosticResult(label, false,
                                context.getString(R.string.network_no_mirror)));
            }
            log.line("automatic mirror probe: " + choice);
            return java.util.Collections.singletonList(
                    new NetworkClient.DiagnosticResult(label, true, choice.toString()));
        } catch (Throwable throwable) {
            log.throwable("automatic mirror probe failed", throwable);
            return java.util.Collections.singletonList(
                    new NetworkClient.DiagnosticResult(
                            context.getString(R.string.network_diagnostics_result),
                            false, throwable.getClass().getSimpleName()));
        }
    }

    private static void requestReportSend(MainFragment fragment, DialogSettingsBinding binding) {
        DiagnosticLog log = lastLog;
        if (log == null || SENDING_REPORT.get()) {
            return;
        }
        Runnable send = () -> sendReport(fragment, binding, log);
        if (lastSuccess) {
            confirmSuccessfulLog(fragment, R.string.network_diag_success_send_message,
                    R.string.network_diag_report_send, send);
        } else {
            send.run();
        }
    }

    private static void requestReportExport(MainFragment fragment,
                                            DialogSettingsBinding binding) {
        DiagnosticLog log = lastLog;
        if (log == null) {
            return;
        }
        Runnable export = () -> exportReport(fragment, log);
        if (lastSuccess) {
            confirmSuccessfulLog(fragment, R.string.network_diag_success_export_message,
                    R.string.network_diag_report_export, export);
        } else {
            export.run();
        }
    }

    private static void confirmSuccessfulLog(MainFragment fragment, int messageRes,
                                             int positiveRes, Runnable action) {
        Context context = fragment.requireContext();
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(R.string.network_diag_success_title)
                .setMessage(messageRes)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(positiveRes, (ignored, which) -> action.run())
                .create();
        fragment.showTrackedDialog(dialog, null);
        UiApplier.INSTANCE.trackDialog(dialog);
        FullscreenActivity.applyFullscreen(dialog.getWindow());
    }

    private static void sendReport(MainFragment fragment, DialogSettingsBinding binding,
                                   DiagnosticLog log) {
        if (!SENDING_REPORT.compareAndSet(false, true)) {
            return;
        }
        final Context context = fragment.requireContext();
        final Context appContext = context.getApplicationContext();
        binding.settingsNetworkReportSend.setEnabled(false);
        binding.settingsNetworkReportSend.setAlpha(0.6f);
        UiToast.show(context, context.getString(R.string.network_diag_report_sending),
                android.widget.Toast.LENGTH_SHORT);
        EXECUTOR.execute(() -> {
            boolean sent = false;
            try {
                sent = CrashReporter.sendDiagnosticLog(appContext, log.encoded());
            } catch (Throwable throwable) {
                log.throwable("diagnostic report send failed", throwable);
            }
            final boolean result = sent;
            android.app.Activity activity = fragment.getActivity();
            if (activity == null) {
                SENDING_REPORT.set(false);
                return;
            }
            activity.runOnUiThread(() -> {
                SENDING_REPORT.set(false);
                if (!fragment.isAdded()) {
                    return;
                }
                binding.settingsNetworkReportSend.setEnabled(true);
                binding.settingsNetworkReportSend.setAlpha(1.0f);
                UiToast.show(context, context.getString(result
                                ? R.string.network_diag_report_sent
                                : R.string.network_diag_report_send_failed),
                        android.widget.Toast.LENGTH_LONG);
            });
        });
    }

    private static void exportReport(MainFragment fragment, DiagnosticLog log) {
        final Context appContext = fragment.requireContext().getApplicationContext();
        EXECUTOR.execute(() -> {
            File file = null;
            try {
                file = log.export(appContext);
            } catch (Throwable throwable) {
                log.throwable("diagnostic report export failed", throwable);
            }
            final File exported = file;
            android.app.Activity activity = fragment.getActivity();
            if (activity == null) {
                return;
            }
            activity.runOnUiThread(() -> {
                if (!fragment.isAdded()) {
                    return;
                }
                if (exported == null) {
                    UiToast.show(fragment.requireContext(),
                            fragment.getString(R.string.network_diag_report_export_failed),
                            android.widget.Toast.LENGTH_LONG);
                    return;
                }
                shareReport(fragment, exported);
            });
        });
    }

    private static void shareReport(MainFragment fragment, File file) {
        Context context = fragment.requireContext();
        try {
            Uri uri = FileProvider.getUriForFile(context,
                    context.getPackageName() + ".fileprovider", file);
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, context.getString(
                            R.string.network_diag_report_subject, BuildConfig.VERSION_NAME))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newUri(context.getContentResolver(), "diagnostics", uri));
            context.startActivity(Intent.createChooser(send,
                    context.getString(R.string.network_diag_report_export)));
        } catch (ActivityNotFoundException exception) {
            UiToast.show(context, context.getString(R.string.network_diag_report_no_app),
                    android.widget.Toast.LENGTH_LONG);
        } catch (Exception exception) {
            UiToast.show(context, context.getString(R.string.network_diag_report_export_failed),
                    android.widget.Toast.LENGTH_LONG);
        }
    }

    private static void renderCustomDns(DialogSettingsBinding binding,
                                        NetworkSettings.DnsProvider provider) {
        boolean custom = provider == NetworkSettings.DnsProvider.CUSTOM;
        binding.settingsCustomDnsContainer.setVisibility(
                custom ? View.VISIBLE : View.GONE);
        binding.settingsDnsValue.setNextFocusDownId(custom
                ? R.id.settings_custom_dns_primary : R.id.settings_proxy_type_value);
        binding.settingsProxyTypeValue.setNextFocusUpId(custom
                ? R.id.settings_custom_dns_secondary : R.id.settings_dns_value);
    }

    private static void renderProxyFields(DialogSettingsBinding binding) {
        NetworkSettings.ProxyType type = NetworkSettings.ProxyType.valueOf(
                binding.settingsProxyTypeValue.getTag().toString());
        boolean enabled = type != NetworkSettings.ProxyType.OFF;
        binding.settingsProxyFields.setVisibility(enabled ? View.VISIBLE : View.GONE);
        binding.settingsProxyTypeValue.setNextFocusDownId(enabled
                ? R.id.settings_proxy_host : R.id.settings_tls_trust_all);
        binding.settingsTlsTrustAll.setNextFocusUpId(enabled
                ? R.id.settings_proxy_password : R.id.settings_proxy_type_value);
    }

    /** The mirror selector only makes sense when the user controls the route via a proxy. */
    private static void renderMirrorField(DialogSettingsBinding binding) {
        NetworkSettings.ProxyType type = NetworkSettings.ProxyType.valueOf(
                binding.settingsProxyTypeValue.getTag().toString());
        int visible = type == NetworkSettings.ProxyType.OFF ? View.GONE : View.VISIBLE;
        binding.settingsMirrorValue.setVisibility(visible);
    }

    private static String mirrorLabel(Context context, String mirror) {
        return "auto".equalsIgnoreCase(mirror)
                ? context.getString(R.string.mirror_auto) : mirror;
    }

    private static String dnsLabel(Context context, NetworkSettings.DnsProvider provider) {
        switch (provider) {
            case IPV4_FIRST:
                return context.getString(R.string.dns_ipv4_first);
            case YANDEX:
                return context.getString(R.string.dns_yandex);
            case CLOUDFLARE:
                return context.getString(R.string.dns_cloudflare);
            case GOOGLE:
                return context.getString(R.string.dns_google);
            case QUAD9:
                return context.getString(R.string.dns_quad9);
            case CUSTOM:
                return context.getString(R.string.dns_custom);
            case SYSTEM:
            default:
                return context.getString(R.string.dns_system);
        }
    }

    private static String proxyTypeLabel(Context context, NetworkSettings.ProxyType type) {
        switch (type) {
            case OFF:
                return context.getString(R.string.proxy_off);
            case SOCKS:
                return context.getString(R.string.proxy_socks);
            case HTTP:
            default:
                return context.getString(R.string.proxy_http);
        }
    }

    private static int indexOf(Enum<?>[] values, Enum<?> value) {
        for (int index = 0; index < values.length; index++) {
            if (values[index] == value) {
                return index;
            }
        }
        return 0;
    }

    private static void setText(TvInputControl input, CharSequence value) {
        input.getEditor().setText(value);
    }

    private static String text(TvInputControl input) {
        CharSequence value = input.getEditor().getText();
        return value == null ? "" : value.toString().trim();
    }
}
