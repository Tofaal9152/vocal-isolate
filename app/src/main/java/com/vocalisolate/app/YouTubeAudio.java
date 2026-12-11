package com.vocalisolate.app;

import android.content.Context;
import android.net.Uri;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLException;
import com.yausername.youtubedl_android.YoutubeDLRequest;

import org.json.JSONException;
import org.json.JSONTokener;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleConsumer;
import java.util.regex.Pattern;

import kotlin.Unit;

final class YouTubeAudio {
    private static final String LINK_ERROR = "Enter a link to one YouTube video.";
    private static final String WATCH_URL = "https://www.youtube.com/watch?v=";
    private static final Pattern VIDEO_ID = Pattern.compile("[a-zA-Z0-9_-]{11}");
    private static final long MAX_DOWNLOAD_BYTES = 250L * 1024 * 1024;
    private static final String FORMATS = "bestaudio[ext=m4a][protocol=https]"
            + "/bestaudio[ext=webm][protocol=https]"
            + "/best[ext=mp4][protocol=https][height<=360][acodec^=mp4a]";

    static final class Download {
        final File file;
        final String title;

        Download(File file, String title) {
            this.file = file;
            this.title = title;
        }
    }

    private YouTubeAudio() {
    }

    static String canonicalUrl(String link) {
        String value = link == null ? "" : link.trim();
        if (value.length() > 4096) {
            throw new IllegalArgumentException(LINK_ERROR);
        }
        if (!value.contains("://")) {
            value = "https://" + value;
        }

        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException exception) {
            throw new IllegalArgumentException(LINK_ERROR, exception);
        }
        String host = uri.getHost();
        if (host == null || uri.getUserInfo() != null || uri.getPort() != -1
                || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException(LINK_ERROR);
        }

        String videoId = null;
        String path = uri.getPath();
        String[] segments = path.split("/", -1);
        switch (host.toLowerCase(Locale.ROOT)) {
            case "youtu.be":
            case "www.youtu.be":
                if (segments.length == 2 || (segments.length == 3 && segments[2].isEmpty())) {
                    videoId = segments[1];
                }
                break;
            case "youtube.com":
            case "www.youtube.com":
            case "m.youtube.com":
            case "music.youtube.com":
                if (path.equals("/watch") || path.equals("/watch/")) {
                    videoId = queryVideoId(uri.getRawQuery());
                } else if (segments.length == 3 && (segments[1].equals("shorts")
                        || segments[1].equals("live") || segments[1].equals("embed"))) {
                    videoId = segments[2];
                }
                break;
            case "youtube-nocookie.com":
            case "www.youtube-nocookie.com":
                if (segments.length == 3 && segments[1].equals("embed")) {
                    videoId = segments[2];
                }
                break;
            default:
                break;
        }
        if (videoId == null || !VIDEO_ID.matcher(videoId).matches()) {
            throw new IllegalArgumentException(LINK_ERROR);
        }
        return WATCH_URL + videoId;
    }

    private static String queryVideoId(String query) {
        if (query == null) {
            return null;
        }
        for (String parameter : query.split("&")) {
            int equals = parameter.indexOf('=');
            if (equals != -1 && Uri.decode(parameter.substring(0, equals)).equals("v")) {
                return Uri.decode(parameter.substring(equals + 1));
            }
        }
        return null;
    }

    static Download download(Context context, String link, File workDir, BooleanSupplier cancelled,
                             DoubleConsumer progress) throws IOException {
        String url = canonicalUrl(link);
        File titleFile = new File(workDir, "title.json");
        YoutubeDL downloader = YoutubeDL.getInstance();
        String processId = UUID.randomUUID().toString();
        checkCancelled(cancelled);

        try {
            downloader.init(context.getApplicationContext());
        } catch (YoutubeDLException | IllegalStateException exception) {
            throw new IOException("Could not start the YouTube downloader.", exception);
        }
        checkCancelled(cancelled);

        YoutubeDLRequest request = new YoutubeDLRequest(url)
                .addOption("--ignore-config")
                .addOption("--no-playlist")
                .addOption("--match-filter", "!is_live")
                .addOption("--no-simulate")
                .addOption("--newline")
                .addOption("--progress")
                .addOption("--progress-delta", 0.2)
                .addOption("--no-colors")
                .addOption("--socket-timeout", 15)
                .addOption("--retries", 2)
                .addOption("--fixup", "never")
                .addOption("--max-filesize", MAX_DOWNLOAD_BYTES)
                .addOption("--format", FORMATS)
                .addOption("--output", new File(workDir, "audio.%(ext)s").getAbsolutePath())
                .addCommands(Arrays.asList("--print-to-file", "after_move:%(title)j",
                        titleFile.getAbsolutePath()));

        Thread cancellation = new Thread(() -> {
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    if (cancelled.getAsBoolean() && downloader.destroyProcessById(processId)) {
                        return;
                    }
                    Thread.sleep(100);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }, "youtube-download-cancellation");
        cancellation.setDaemon(true);
        cancellation.start();
        try {
            progress.accept(0);
            downloader.execute(request, processId, (percent, eta, line) -> {
                if (percent >= 0 && !cancelled.getAsBoolean()) {
                    progress.accept(Math.min(1, percent / 100.0));
                }
                return Unit.INSTANCE;
            });
            checkCancelled(cancelled);

            File audio = null;
            for (String extension : new String[]{"m4a", "webm", "mp4"}) {
                File candidate = new File(workDir, "audio." + extension);
                if (candidate.isFile() && candidate.length() > 0) {
                    audio = candidate;
                    break;
                }
            }
            if (audio == null || audio.length() > MAX_DOWNLOAD_BYTES) {
                throw new IOException("This video has no downloadable audio within the size limit.");
            }
            progress.accept(1);
            return new Download(audio, readTitle(titleFile));
        } catch (YoutubeDL.CanceledException exception) {
            throw new CancellationException();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        } catch (YoutubeDLException exception) {
            checkCancelled(cancelled);
            throw new IOException(downloadError(exception.getMessage()), exception);
        } finally {
            cancellation.interrupt();
        }
    }

    private static String readTitle(File file) {
        if (!file.isFile() || file.length() > 16_384) {
            return "YouTube audio";
        }
        try {
            String text = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            Object value = new JSONTokener(text).nextValue();
            if (value instanceof String) {
                String title = ((String) value).replaceAll("\\p{Cntrl}+", " ").trim();
                if (!title.isEmpty()) {
                    return title.substring(0, Math.min(title.length(), 160));
                }
            }
        } catch (IOException | JSONException ignored) {
            // The audio is usable even if YouTube omits title metadata.
        }
        return "YouTube audio";
    }

    private static String downloadError(String detail) {
        String text = detail == null ? "" : detail.toLowerCase(Locale.ROOT);
        if (text.contains("sign in") || text.contains("private video") || text.contains("403")
                || text.contains("captcha")) {
            return "YouTube restricted this audio. Try a different public video.";
        }
        if (text.contains("timed out") || text.contains("network is unreachable")
                || text.contains("resolve host") || text.contains("name or service not known")
                || text.contains("unable to download webpage")) {
            return "Could not reach YouTube. Check your internet connection and try again.";
        }
        if (text.contains("requested format is not available") || text.contains("no video formats")) {
            return "YouTube did not provide a usable audio stream for this video.";
        }
        if (text.contains("not available") || text.contains("unavailable")) {
            return "This YouTube video is unavailable.";
        }
        return "Could not download audio from this YouTube video.";
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException();
        }
    }
}
