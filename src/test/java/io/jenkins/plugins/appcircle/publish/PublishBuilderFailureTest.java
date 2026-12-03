package io.jenkins.plugins.appcircle.publish;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import hudson.AbortException;
import hudson.EnvVars;
import hudson.Launcher;
import hudson.model.AbstractBuild;
import hudson.model.BuildListener;
import hudson.model.FreeStyleBuild;
import hudson.model.FreeStyleProject;
import hudson.model.Result;
import hudson.util.StreamTaskListener;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestBuilder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class PublishBuilderFailureTest {
    private static final String PROFILE = "Example Publish Profile";
    private static final String NOTHING_TO_DO = "Nothing to do: enable 'upload' and/or 'publish'.";

    private HttpServer server;
    private String baseUrl;
    private final AtomicInteger publishStatus = new AtomicInteger(1);
    private final AtomicReference<String> queue = new AtomicReference<>("{\"data\":[]}");
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();

    interface InBuild {
        void run(AbstractBuild<?, ?> build, Launcher launcher) throws Throwable;
    }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if (method.equals("POST") && path.equals("/auth/v2/token")) {
            send(exchange, 200, "{\"access_token\":\"token\"}");
        } else if (path.equals("/publish/v2/profiles/ios")) {
            send(exchange, 200, "[{\"id\":\"profile-1\",\"name\":\"" + PROFILE + "\"}]");
        } else if (path.equals("/build/v1/queue/my-dashboard")) {
            send(exchange, 200, queue.get());
        } else if (path.equals("/publish/v2/profiles/ios/profile-1/app-versions")) {
            send(exchange, 200, "[{\"id\":\"version-1\",\"releaseCandidate\":true}]");
        } else if (path.equals("/publish/v2/profiles/ios/profile-1/app-versions/version-1/publish")) {
            send(exchange, 200, "{\"steps\":[{\"publishId\":\"publish-1\"}]}");
        } else if (method.equals("POST") && path.equals("/publish/v2/profiles/ios/profile-1/publish/publish-1")) {
            send(exchange, 200, "{}");
        } else if (path.equals("/publish/v1/profiles/ios/profile-1/app-versions/version-1/publish")) {
            send(exchange, 200, "{\"status\":" + publishStatus.get() + ",\"steps\":[]}");
        } else {
            send(exchange, 404, "{}");
        }
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private PublishBuilder publishOnly(String profile, String endpoint) {
        PublishBuilder builder = new PublishBuilder("my-pat", "ios", profile);
        builder.setPublish(true);
        builder.setAuthEndpoint(endpoint);
        builder.setApiEndpoint(endpoint);
        return builder;
    }

    private void inBuild(JenkinsRule j, InBuild body) throws Throwable {
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        FreeStyleProject project = j.createFreeStyleProject();
        project.getBuildersList().add(new TestBuilder() {
            @Override
            public boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
                try {
                    body.run(build, launcher);
                } catch (Throwable t) {
                    thrown.set(t);
                }
                return true;
            }
        });
        project.scheduleBuild2(0).get();
        if (thrown.get() != null) {
            throw thrown.get();
        }
    }

    private void perform(PublishBuilder builder, AbstractBuild<?, ?> build, Launcher launcher) throws Exception {
        builder.perform(
                build,
                build.getWorkspace(),
                new EnvVars(),
                launcher,
                new StreamTaskListener(log, StandardCharsets.UTF_8));
    }

    private String log() {
        return log.toString(StandardCharsets.UTF_8);
    }

    @Test
    void validationFailuresThrowAbortException(JenkinsRule j) throws Throwable {
        inBuild(j, (build, launcher) -> {
            PublishBuilder nothing = new PublishBuilder("my-pat", "ios", PROFILE);
            AbortException error = assertThrows(AbortException.class, () -> perform(nothing, build, launcher));
            assertEquals(NOTHING_TO_DO, error.getMessage());

            PublishBuilder platform = new PublishBuilder("my-pat", "windows", PROFILE);
            platform.setPublish(true);
            error = assertThrows(AbortException.class, () -> perform(platform, build, launcher));
            assertEquals("Invalid platform: windows. Use 'ios' or 'android'.", error.getMessage());
        });
    }

    @Test
    void invalidUriAbortsAndInterruptStaysInterrupt(JenkinsRule j) throws Throwable {
        inBuild(j, (build, launcher) -> {
            PublishBuilder upload = new PublishBuilder("my-pat", "ios", PROFILE);
            upload.setUpload(true);
            upload.setAppPath("app.ipa");
            upload.setAuthEndpoint("http://bad host");
            upload.setApiEndpoint("http://bad host");
            AbortException error = assertThrows(AbortException.class, () -> perform(upload, build, launcher));
            assertTrue(error.getMessage().startsWith("Invalid URI: "), error.getMessage());
            assertTrue(error.getMessage().contains("bad host"), error.getMessage());

            PublishBuilder refused = publishOnly(PROFILE, "http://127.0.0.1:1");
            try {
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> perform(refused, build, launcher));
            } finally {
                Thread.interrupted();
            }

            publishStatus.set(99);
            try {
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> perform(publishOnly(PROFILE, baseUrl), build, launcher));
            } finally {
                Thread.interrupted();
            }
        });
    }

    @Test
    void publishServiceFailuresThrowAbortException(JenkinsRule j) throws Throwable {
        publishStatus.set(1);
        inBuild(j, (build, launcher) -> {
            AbortException error = assertThrows(
                    AbortException.class, () -> perform(publishOnly("Missing Profile", baseUrl), build, launcher));
            assertEquals("Publish profile 'Missing Profile' not found for platform 'ios'.", error.getMessage());

            error = assertThrows(AbortException.class, () -> perform(publishOnly(PROFILE, baseUrl), build, launcher));
            assertEquals("Publish failed for profile '" + PROFILE + "'.", error.getMessage());
            assertTrue(log().contains("Publish failed."), log());

            queue.set("{\"data\":[{\"publishId\":\"publish-2\",\"profileId\":\"profile-1\"}]}");
            error = assertThrows(AbortException.class, () -> perform(publishOnly(PROFILE, baseUrl), build, launcher));
            assertEquals(
                    "A publish is already in progress for profile '" + PROFILE + "'. Not starting a new one.",
                    error.getMessage());
        });
    }

    @Test
    void successfulPublishDoesNotThrow(JenkinsRule j) throws Throwable {
        publishStatus.set(0);
        inBuild(j, (build, launcher) -> perform(publishOnly(PROFILE, baseUrl), build, launcher));
        assertTrue(log().contains("Publish completed successfully."), log());
    }

    @Test
    void freestyleBuildsFailWithErrorLine(JenkinsRule j) throws Exception {
        FreeStyleProject nothing = j.createFreeStyleProject();
        nothing.getBuildersList().add(new PublishBuilder("my-pat", "ios", PROFILE));
        FreeStyleBuild build = j.buildAndAssertStatus(Result.FAILURE, nothing);
        j.assertLogContains("ERROR: " + NOTHING_TO_DO, build);

        publishStatus.set(1);
        FreeStyleProject failed = j.createFreeStyleProject();
        failed.getBuildersList().add(publishOnly(PROFILE, baseUrl));
        build = j.buildAndAssertStatus(Result.FAILURE, failed);
        j.assertLogContains("ERROR: Publish failed for profile '" + PROFILE + "'.", build);
    }
}
