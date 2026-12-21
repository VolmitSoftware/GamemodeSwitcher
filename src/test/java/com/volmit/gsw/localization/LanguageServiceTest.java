package com.volmit.gsw.localization;

import art.arcane.volmlib.util.localization.LanguageAudience;
import art.arcane.volmlib.util.localization.LanguageCatalogMerge;
import art.arcane.volmlib.util.localization.LanguageMeta;
import art.arcane.volmlib.util.localization.LanguageUpstreamSync;
import art.arcane.volmlib.util.localization.LocaleOverlay;
import art.arcane.volmlib.util.localization.LocalizationCandidate;
import art.arcane.volmlib.util.localization.LocalizationSnapshot;
import art.arcane.volmlib.util.localization.MessageArgs;
import art.arcane.volmlib.util.localization.MessageCatalog;
import art.arcane.volmlib.util.localization.MessageKey;
import art.arcane.volmlib.util.localization.PluralSelector;
import art.arcane.volmlib.util.localization.PluginLanguageEditor;
import art.arcane.volmlib.util.localization.PluginLanguageService;
import art.arcane.volmlib.util.localization.TextValue;
import art.arcane.volmlib.util.localization.TomlLanguageEditor;
import art.arcane.volmlib.util.localization.TomlLanguageParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class LanguageServiceTest {
    @TempDir
    Path directory;

    @Test
    void createsOnlyEnglishAndListsSeventeenRemoteTranslations() throws IOException {
        LanguageService service = service();
        service.initialize("en_US");
        assertThat(service.availableLocales()).hasSize(18).contains("en_US", "ja-JP", "zh_TW");
        assertThat(service.languageDirectory().list()).containsExactlyInAnyOrder("en_US.toml", ".upstream");
        assertThat(service.sourceFailure()).isEmpty();
        assertThat(service.sourceDescription()).startsWith("VolmitSoftware/GamemodeSwitcher@");
        assertThat(directory.resolve("languages/.upstream/en_US.toml")).isRegularFile();
        String content = Files.readString(service.languageFile("en_US").toPath());
        assertThat(content).contains("=== Variables ===", "MiniMessage", "{mode}", "{world}", "GitHub");
        assertVariableHeader(content, SwitcherMessages.catalog());
        service.close();
    }

    @Test
    void remoteLocalePreparationUsesEnglishWithoutCreatingTheMissingFile() throws IOException {
        LanguageService service = service();
        service.initialize("de_DE");

        assertThat(service.prepare("de_DE").selectionReady()).isFalse();
        assertThat(service.languageDirectory().list()).containsExactlyInAnyOrder("en_US.toml", ".upstream");
        assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Creative");
        assertThat(service.isRepositoryLocale("JA_jp")).isTrue();
        service.close();
    }

    @Test
    void repositoryCatalogsAreCompleteAndDocumentEveryVariable() throws IOException {
        LanguageService service = service();
        service.initialize("en_US");
        MessageCatalog catalog = SwitcherMessages.catalog();
        Path sources = Path.of(System.getProperty("gamemodeswitcher.projectDir"), "src/main/resources/languages");
        for (String locale : service.availableLocales()) {
            if (locale.equals("en_US")) {
                continue;
            }
            String content = Files.readString(sources.resolve(locale + ".toml"));
            Map<String, String> values = TomlLanguageParser.parseText(content);
            assertThat(values.keySet()).as(locale).containsExactlyInAnyOrderElementsOf(catalog.ids());
            assertThat(TomlLanguageParser.parseValidText(content, catalog)).as(locale).hasSameSizeAs(values);
            service.validateContent(locale, content);
            LocaleOverlay.Builder overlay = LocaleOverlay.builder(locale);
            values.forEach(overlay::text);
            LocalizationSnapshot.create(new LocalizationCandidate(catalog, List.of(overlay.build()), PluralSelector.oneOther()));
            for (MessageKey key : catalog.keys()) {
                assertThat(values.get(key.id())).as(locale + ":" + key.id()).isNotBlank();
            }
            assertVariableHeader(content, catalog);
        }
        service.close();
    }

    @Test
    void installStillCompletesWhenTheWatcherNotificationFails() throws Exception {
        TestRepository repository = new TestRepository();
        repository.files.put(TestRepository.REVISION_ONE + "/de_DE", "[mode]\ncreative = \"Bauen\"\n");
        LanguageService service = repository.service(directory);
        service.setSelfWriteListener((file, content) -> {
            throw new IllegalStateException("Observer failed");
        });
        try {
            assertThat(service.requestInstall("de_DE").get(10L, TimeUnit.SECONDS)).contains("Bauen");
            assertThat(service.prepare("de_DE").selectionReady()).isTrue();
        } finally {
            service.close();
        }
    }

    @Test
    void installRequestsPreserveAnExistingEditedLanguageFile() throws Exception {
        LanguageService service = service();
        String content = "# Local edit\n[mode]\ncreative = \"Bauen\"\n";
        write("de_DE", content);

        assertThat(service.requestInstall("de_DE").get(5L, TimeUnit.SECONDS)).isEqualTo(content);
        assertThat(Files.readString(service.languageFile("de_DE").toPath())).isEqualTo(content);
        service.close();
    }

    @Test
    void upstreamSyncMergesTheBranchHeadAndKeepsLocalEditsAndCustomFiles() throws Exception {
        TestRepository repository = new TestRepository();
        repository.files.put(TestRepository.REVISION_ONE + "/fr_FR",
                "# fr v1\n\n[mode]\nsurvival = \"Survie\"\ncreative = \"Créatif\"\n");
        LanguageService service = repository.service(directory);
        List<String> selfWrites = new ArrayList<>();
        service.setSelfWriteListener((file, content) -> selfWrites.add(file.getName()));
        try {
            service.reload("en_US");
            PluginLanguageService selections = selections(service);
            UUID playerId = UUID.randomUUID();

            assertThat(service.requestInstall("fr_FR").get(10L, TimeUnit.SECONDS)).contains("Survie");
            assertThat(directory.resolve("languages/.upstream/fr_FR.toml")).isRegularFile();
            assertThat(directory.resolve("languages/.upstream/upstream.properties")).isRegularFile();
            assertThat(selfWrites).contains("fr_FR.toml");
            selections.selectPlayer(playerId, "fr_FR").get(5L, TimeUnit.SECONDS);
            assertThat(LanguageAudience.call(playerId, () -> service.render(SwitcherMessages.MODE_SURVIVAL)))
                    .isEqualTo("Survie");

            service.updateMessage("fr_FR", SwitcherMessages.MODE_CREATIVE.id(), "Bâtisseur");
            String custom = "[meta]\nname = \"Pirate Speak\"\nbase = \"fr_FR\"\n\n[mode]\nsurvival = \"Arr\"\n";
            write("pirate", custom);
            repository.revision.set(TestRepository.REVISION_TWO);
            repository.files.put(TestRepository.REVISION_TWO + "/fr_FR",
                    "# fr v2\n\n[mode]\nsurvival = \"Survie v2\"\ncreative = \"Créatif v2\"\nadventure = \"Aventure\"\n");

            LanguageUpstreamSync.SyncReport report = service.updateAction().update().get(10L, TimeUnit.SECONDS);

            assertThat(report.failure()).isEmpty();
            assertThat(report.changedLocales()).containsExactly("fr_FR");
            LanguageCatalogMerge.MergeResult result = report.merged().get("fr_FR");
            assertThat(result.kept()).containsExactly(SwitcherMessages.MODE_CREATIVE.id());
            assertThat(result.added()).containsExactly(SwitcherMessages.MODE_ADVENTURE.id());
            String merged = Files.readString(service.languageFile("fr_FR").toPath());
            assertThat(merged).startsWith("# fr v2\n").contains("Survie v2", "Bâtisseur", "Aventure")
                    .doesNotContain("Créatif v2");
            assertThat(Files.readString(directory.resolve("languages/.upstream/fr_FR.toml"))).contains("Créatif v2");
            assertThat(Files.readString(service.languageFile("pirate").toPath())).isEqualTo(custom);
            assertThat(LanguageAudience.call(playerId, () -> service.render(SwitcherMessages.MODE_ADVENTURE)))
                    .isEqualTo("Aventure");
            assertThat(service.upstreamStatus()).isPresent();
            assertThat(service.upstreamStatus().get().revision()).contains(TestRepository.REVISION_TWO);

            LanguageUpstreamSync.SyncReport unchanged = service.updateAction().update().get(10L, TimeUnit.SECONDS);

            assertThat(unchanged.unchanged()).isTrue();
            assertThat(unchanged.changedLocales()).isEmpty();
            assertThat(Files.readString(service.languageFile("fr_FR").toPath())).isEqualTo(merged);
        } finally {
            service.close();
        }
    }

    @Test
    void repeatedChecksInsideTheMinimumIntervalReportTheCooldown() throws Exception {
        TestRepository repository = new TestRepository();
        LanguageService service = repository.service(directory, Duration.ofMinutes(5L));
        try {
            service.reload("en_US");
            assertThat(service.startUpstreamCheck().get(10L, TimeUnit.SECONDS).coolingDown()).isFalse();

            LanguageUpstreamSync.SyncReport repeated = service.updateAction().update().get(10L, TimeUnit.SECONDS);

            assertThat(repeated.coolingDown()).isTrue();
            assertThat(repeated.cooldownRemaining()).isNotBlank();
        } finally {
            service.close();
        }
    }

    @Test
    void customLocaleMetaProvidesDisplayNameAndBaseFallback() throws Exception {
        LanguageService service = service();
        try {
            service.reload("en_US");
            write("de_DE", "[mode]\nsurvival = \"Überleben\"\ncreative = \"Kreativ\"\n");
            write("de_AT", "[meta]\nname = \"Österreichisch\"\nbase = \"de_DE\"\n\n[mode]\nsurvival = \"Überleben, Oida\"\n");

            assertThat(service.prepare("de_AT").selectionReady()).isTrue();
            assertThat(service.availableLocales()).contains("de_AT", "de_DE");
            assertThat(service.displayNames().displayName("de_AT")).isEqualTo("Österreichisch");
            assertThat(service.displayNames().displayName("de_DE")).isNull();
            assertThat(service.meta("de_AT").base()).contains("de_DE");

            PluginLanguageService selections = selections(service);
            UUID playerId = UUID.randomUUID();
            selections.selectPlayer(playerId, "de_AT").get(5L, TimeUnit.SECONDS);

            assertThat(LanguageAudience.call(playerId, () -> service.render(SwitcherMessages.MODE_SURVIVAL)))
                    .isEqualTo("Überleben, Oida");
            assertThat(LanguageAudience.call(playerId, () -> service.render(SwitcherMessages.MODE_CREATIVE)))
                    .isEqualTo("Kreativ");
            assertThat(LanguageAudience.call(playerId, () -> service.render(SwitcherMessages.MODE_ADVENTURE)))
                    .isEqualTo("Adventure");

            service.prepare("pirate");
            LanguageMeta generated = LanguageMeta.parse(Files.readString(service.languageFile("pirate").toPath()));

            assertThat(generated.name()).contains("pirate");
            assertThat(generated.base()).contains("en_US");
            assertThat(service.availableLocales()).contains("pirate");
        } finally {
            service.close();
        }
    }

    @Test
    void englishReferenceGainsNewCatalogKeysWhileKeepingEdits() throws IOException {
        LanguageService first = service();
        first.prepare("en_US");
        first.close();
        Path english = directory.resolve("languages/en_US.toml");
        Path sidecar = directory.resolve("languages/.upstream/en_US.toml");
        String olderReference = TomlLanguageEditor.remove(Files.readString(sidecar),
                SwitcherMessages.MODE_ADVENTURE.id()).content();
        Files.writeString(sidecar, olderReference);
        Files.writeString(english, TomlLanguageEditor.upsertText(olderReference, SwitcherMessages.MODE_CREATIVE.id(),
                "Builder").content());

        LanguageService service = service();
        try {
            service.reload("en_US");
            Map<String, String> values = TomlLanguageParser.parseText(Files.readString(english));

            assertThat(values).containsKey(SwitcherMessages.MODE_ADVENTURE.id());
            assertThat(values.get(SwitcherMessages.MODE_CREATIVE.id())).isEqualTo("Builder");
            assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Builder");
            assertThat(TomlLanguageParser.parseText(Files.readString(sidecar)))
                    .containsKey(SwitcherMessages.MODE_ADVENTURE.id());
        } finally {
            service.close();
        }
    }

    @Test
    void preservesExistingPartialFilesAndFallsBackToBuiltInEnglish() throws IOException {
        LanguageService service = service();
        write("fr_FR", "[mode]\nsurvival = \"Local survival\"\ncreative = 42\nadventure = \"{wrong}\"\n");
        String original = Files.readString(service.languageFile("fr_FR").toPath());
        service.reload("fr_FR");

        assertThat(service.render(SwitcherMessages.MODE_SURVIVAL)).isEqualTo("Local survival");
        assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Creative");
        assertThat(service.render(SwitcherMessages.MODE_ADVENTURE)).isEqualTo("Adventure");
        assertThat(Files.readString(service.languageFile("fr_FR").toPath())).isEqualTo(original);
    }

    @Test
    void compatibilityRequiresVersionPlaceholdersAndPreservesLocalText() throws IOException {
        LanguageService service = service();
        write("fr_FR", "[command.status]\ncompatibility = \"Custom requirements: {scheduler}\"\n");
        String original = Files.readString(service.languageFile("fr_FR").toPath());
        service.reload("fr_FR");

        String rendered = service.render(SwitcherMessages.STATUS_COMPATIBILITY, MessageArgs.builder()
                .untrusted("java", "25").untrusted("minecraft", "26.1-26.4.1")
                .untrusted("scheduler", "Folia").build());
        assertThat(rendered).contains("Java 25 / Minecraft 26.1-26.4.1", "Folia");
        assertThat(Files.readString(service.languageFile("fr_FR").toPath())).isEqualTo(original);
        service.close();
    }

    @Test
    void malformedSelectedFileUsesEnglishWithoutReplacingTheFile() throws IOException {
        LanguageService service = service();
        byte[] content = "[mode\ncreative = \"broken\"\n".getBytes(StandardCharsets.UTF_8);
        write("fr_FR", new String(content, StandardCharsets.UTF_8));
        service.reload("fr_FR");

        assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Creative");
        assertThat(Files.readAllBytes(service.languageFile("fr_FR").toPath())).containsExactly(content);
    }

    @Test
    void personalMissingEntriesNeverUseTheNonEnglishServerLocale() throws Exception {
        LanguageService service = service();
        write("fr_FR", "[mode]\ncreative = \"Server creative\"\n");
        write("de_DE", "[mode]\nsurvival = \"Personal survival\"\n");
        service.reload("fr_FR");
        PluginLanguageService selections = service.initializeSelections(() -> "fr_FR", (locale, snapshot) -> service.reload(locale));
        UUID playerId = UUID.randomUUID();
        try {
            selections.selectPlayer(playerId, "de_DE").get(5, TimeUnit.SECONDS);
            assertThat(LanguageAudience.call(playerId, () -> service.render(SwitcherMessages.MODE_SURVIVAL)))
                    .isEqualTo("Personal survival");
            assertThat(LanguageAudience.call(playerId, () -> service.render(SwitcherMessages.MODE_CREATIVE)))
                    .isEqualTo("Creative");
            assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Server creative");
            assertThat(directory.resolve("languages/language-preferences.properties")).isRegularFile();
        } finally {
            service.close();
        }
    }

    @Test
    void pendingPersonalSelectionUsesEnglishInsteadOfTheServerLanguage() throws Exception {
        LanguageService service = service();
        write("fr_FR", "[mode]\ncreative = \"Server creative\"\n");
        write("de_DE", "[mode]\nsurvival = \"Personal survival\"\n");
        service.reload("fr_FR");
        PluginLanguageService selections = service.initializeSelections(() -> "fr_FR", (locale, snapshot) -> service.reload(locale));
        UUID playerId = UUID.randomUUID();
        try {
            selections.selectPlayer(playerId, "de_DE").get(5, TimeUnit.SECONDS);
            selections.invalidate();
            synchronized (service) {
                assertThat(LanguageAudience.call(playerId, () -> service.render(SwitcherMessages.MODE_CREATIVE)))
                        .isEqualTo("Creative");
            }
        } finally {
            service.close();
        }
    }

    @Test
    void malformedPersonalCatalogSurvivesAnUnrelatedDefaultReloadAndCanBeRepaired() throws Exception {
        LanguageService service = service();
        write("fr_FR", "[mode]\ncreative = \"Server creative\"\n");
        write("de_DE", "[mode]\ncreative = \"Personal creative\"\n");
        service.reload("fr_FR");
        PluginLanguageService selections = service.initializeSelections(() -> "fr_FR",
                (locale, snapshot) -> service.reload(locale));
        UUID player = UUID.randomUUID();
        try {
            selections.selectPlayer(player, "de_DE").get(5, TimeUnit.SECONDS);
            write("de_DE", "[unterminated");
            write("fr_FR", "[mode]\ncreative = \"Updated server creative\"\n");
            service.reload("fr_FR");
            service.reloadInstalledLocales();

            assertThat(LanguageAudience.call(player, () -> service.render(SwitcherMessages.MODE_CREATIVE)))
                    .isEqualTo("Personal creative");
            assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Updated server creative");
            assertThat(Files.readString(service.languageFile("de_DE").toPath())).isEqualTo("[unterminated");

            write("de_DE", "[mode]\ncreative = \"Repaired personal creative\"\n");
            service.reloadInstalledLocales();
            assertThat(LanguageAudience.call(player, () -> service.render(SwitcherMessages.MODE_CREATIVE)))
                    .isEqualTo("Repaired personal creative");
            assertThat(selections.playerLocale(player)).contains("de_DE");
        } finally {
            service.close();
        }
    }

    @Test
    void personalHotReloadUsesEnglishForMissingEntriesAndKeepsOtherTranslations() throws Exception {
        LanguageService service = service();
        write("fr_FR", "[mode]\ncreative = \"Server creative\"\n");
        write("de_DE", "[mode]\ncreative = \"Personal creative\"\n");
        service.reload("fr_FR");
        PluginLanguageService selections = service.initializeSelections(() -> "fr_FR",
                (locale, snapshot) -> service.reload(locale));
        UUID player = UUID.randomUUID();
        try {
            selections.selectPlayer(player, "de_DE").get(5, TimeUnit.SECONDS);
            write("de_DE", "[mode]\nsurvival = \"Personal survival\"\n");
            service.reloadInstalledLocales();
            assertThat(LanguageAudience.call(player, () -> service.render(SwitcherMessages.MODE_CREATIVE)))
                    .isEqualTo("Creative");
            assertThat(LanguageAudience.call(player, () -> service.render(SwitcherMessages.MODE_SURVIVAL)))
                    .isEqualTo("Personal survival");
            assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Server creative");
            assertThat(selections.playerLocale(player)).contains("de_DE");
        } finally {
            service.close();
        }
    }

    @Test
    void deletedPersonalCatalogUsesEnglishWithoutRecreatingItOrChangingTheSavedChoice() throws Exception {
        LanguageService service = service();
        write("fr_FR", "[mode]\ncreative = \"Server creative\"\n");
        write("de_DE", "[mode]\ncreative = \"Personal creative\"\n");
        service.reload("fr_FR");
        PluginLanguageService selections = service.initializeSelections(() -> "fr_FR",
                (locale, snapshot) -> service.reload(locale));
        UUID player = UUID.randomUUID();
        try {
            selections.selectPlayer(player, "de_DE").get(5, TimeUnit.SECONDS);
            Files.delete(service.languageFile("de_DE").toPath());
            service.reload("fr_FR");
            service.reloadInstalledLocales();
            assertThat(LanguageAudience.call(player, () -> service.render(SwitcherMessages.MODE_CREATIVE)))
                    .isEqualTo("Creative");
            assertThat(service.languageFile("de_DE")).doesNotExist();
            assertThat(selections.playerLocale(player)).contains("de_DE");
            assertThat(Files.readString(directory.resolve("languages/language-preferences.properties")))
                    .contains(player + "=de_DE");

            write("de_DE", "[mode]\ncreative = \"Restored personal creative\"\n");
            service.reloadInstalledLocales();
            assertThat(LanguageAudience.call(player, () -> service.render(SwitcherMessages.MODE_CREATIVE)))
                    .isEqualTo("Restored personal creative");
            assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Server creative");
        } finally {
            service.close();
        }
    }

    @Test
    void editorPreservesCommentsAndUnrelatedValues() throws IOException {
        LanguageService service = service();
        write("fr_FR", "# Local messages\n[mode]\ncreative = \"Build\"\n\n[custom]\nnumber = 4\n");
        service.reload("fr_FR");
        service.updateMessage("fr_FR", SwitcherMessages.MODE_CREATIVE.id(), "Builder");

        assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Builder");
        assertThat(Files.readString(service.languageFile("fr_FR").toPath()))
                .contains("# Local messages", "number = 4", "Builder");
    }

    @Test
    void editorRejectsInvalidPlaceholdersAndMarkupBeforeWriting() throws IOException {
        LanguageService service = service();
        service.reload("en_US");
        byte[] before = Files.readAllBytes(service.languageFile("en_US").toPath());

        assertThatThrownBy(() -> service.updateMessage("en_US", SwitcherMessages.SWITCH_SUCCESS.id(), "Missing mode"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> service.updateMessage("en_US", SwitcherMessages.SWITCH_SUCCESS.id(), "<red>{mode}"))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> service.updateMessage("en_US", SwitcherMessages.SWITCH_SUCCESS.id(), "<hover:show_text:'{mode}'>text</hover>"))
                .isInstanceOf(IOException.class);
        assertThat(Files.readAllBytes(service.languageFile("en_US").toPath())).containsExactly(before);
    }

    @Test
    void editorRejectsAStaleMessage() throws Exception {
        LanguageService service = service();
        service.reload("en_US");
        PluginLanguageEditor.Options editor = service.editorOptions();
        TextValue original = (TextValue) editor.loader().load("en_US").value(SwitcherMessages.MODE_CREATIVE);
        service.updateMessage("en_US", SwitcherMessages.MODE_CREATIVE.id(), "Building");

        assertThatThrownBy(() -> editor.writer().write(new PluginLanguageEditor.Edit("en_US",
                SwitcherMessages.MODE_CREATIVE.id(), original, new TextValue("Other"))))
                .isInstanceOf(IOException.class).hasMessageContaining("changed");
        assertThat(service.render(SwitcherMessages.MODE_CREATIVE)).isEqualTo("Building");
    }

    @Test
    void escapesUntrustedArgumentsAndResolvesLocaleAliases() throws IOException {
        LanguageService service = service();
        service.reload("en_US");
        String rendered = service.render(SwitcherMessages.SWITCH_BLOCKED_WORLD,
                MessageArgs.builder().untrusted("world", "<red>&c[FF0000]world").build());

        assertThat(rendered).contains("\\<red>", "\\&c", "\\[FF0000]");
        assertThat(service.languageFile("JA_jp")).isEqualTo(service.languageFile("ja-JP"));
        assertThatThrownBy(() -> service.prepare("../outside")).isInstanceOf(IllegalArgumentException.class);
    }

    private LanguageService service() {
        return new LanguageService(directory.toFile(), Logger.getLogger(LanguageServiceTest.class.getName()));
    }

    private PluginLanguageService selections(LanguageService service) {
        return service.initializeSelections(() -> "en_US",
                (locale, snapshot) -> service.install(new LanguageService.PreparedLanguage(
                        locale, service.languageFile(locale), snapshot, true)));
    }

    private void assertVariableHeader(String content, MessageCatalog catalog) {
        String header = content.substring(0, content.indexOf("\n["));
        for (MessageKey key : catalog.keys()) {
            for (String variable : key.placeholders()) {
                assertThat(header).as(key.id()).contains("#   {" + variable + "}  ");
            }
        }
    }

    private void write(String locale, String content) throws IOException {
        Files.createDirectories(directory.resolve("languages"));
        Files.writeString(directory.resolve("languages/" + locale + ".toml"), content);
    }

    private static final class TestRepository {
        private static final String REVISION_ONE = "1111111111111111111111111111111111111111";
        private static final String REVISION_TWO = "2222222222222222222222222222222222222222";


        private final AtomicReference<String> revision = new AtomicReference<>(REVISION_ONE);
        private final Map<String, String> files = new ConcurrentHashMap<>();

        private LanguageService service(Path dataFolder) throws IOException, InterruptedException {
            return service(dataFolder, Duration.ZERO);
        }

        private LanguageService service(Path dataFolder, Duration interval) throws IOException, InterruptedException {
            HttpClient client = mock(HttpClient.class);
            when(client.send(any(HttpRequest.class), any())).thenAnswer(call -> respond(call.getArgument(0)));
            HttpClient.Builder builder = mock(HttpClient.Builder.class, RETURNS_SELF);
            when(builder.build()).thenReturn(client);
            URI root = URI.create("https://languages.invalid/");
            try (var clients = mockStatic(HttpClient.class)) {
                clients.when(HttpClient::newBuilder).thenReturn(builder);
                return new LanguageService(dataFolder.toFile(), Logger.getLogger(LanguageServiceTest.class.getName()),
                        root.resolve("api/"), root.resolve("raw/"), interval);
            }
        }

        @SuppressWarnings("unchecked")
        private HttpResponse<InputStream> respond(HttpRequest request) {
            String path = request.uri().getPath();
            String etag = "\"" + revision.get() + "\"";
            HttpResponse<InputStream> response = mock(HttpResponse.class);
            String content;
            if (path.startsWith("/api/")) {
                boolean unchanged = request.headers().firstValue("If-None-Match").filter(etag::equals).isPresent();
                when(response.statusCode()).thenReturn(unchanged ? 304 : 200);
                content = unchanged ? "" : "[{\"sha\":" + etag + "}]";
            } else if (path.startsWith("/raw/")) {
                String[] parts = path.split("/");
                content = files.get(parts[4] + "/" + parts[parts.length - 1].replace(".toml", ""));
                when(response.statusCode()).thenReturn(content == null ? 404 : 200);
            } else {
                throw new AssertionError("Unexpected request: " + request.uri());
            }
            when(response.headers()).thenReturn(HttpHeaders.of(Map.of("ETag", List.of(etag)), (k, v) -> true));
            when(response.body()).thenReturn(new ByteArrayInputStream(
                    content == null ? new byte[0] : content.getBytes(StandardCharsets.UTF_8)));
            return response;
        }
    }
}
