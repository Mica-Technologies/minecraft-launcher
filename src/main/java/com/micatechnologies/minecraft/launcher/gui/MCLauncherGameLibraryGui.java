/*
 * Copyright (c) 2026 Mica Technologies
 *
 * This program is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License,
 * or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty
 * of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.micatechnologies.minecraft.launcher.gui;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.micatechnologies.minecraft.launcher.LauncherCore;
import com.micatechnologies.minecraft.launcher.consts.ModPackConstants;
import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.files.Logger;
import com.micatechnologies.minecraft.launcher.game.modpack.GameModPack;
import com.micatechnologies.minecraft.launcher.game.modpack.GameModPackManager;
import com.micatechnologies.minecraft.launcher.game.modpack.VanillaVersionManager;
import com.micatechnologies.minecraft.launcher.utilities.AnnouncementManager;
import com.micatechnologies.minecraft.launcher.utilities.NotificationManager;
import com.micatechnologies.minecraft.launcher.utilities.SystemUtilities;
import io.github.palexdev.materialfx.controls.MFXButton;
import io.github.palexdev.materialfx.controls.MFXComboBox;
import io.github.palexdev.materialfx.controls.MFXTextField;
import javafx.collections.FXCollections;
import javafx.animation.PauseTransition;
import javafx.fxml.FXML;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.CacheHint;
import javafx.scene.Cursor;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;

import javafx.scene.control.ScrollPane;
import javafx.scene.layout.RowConstraints;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Rectangle;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Unified "Game Library" screen — combines what used to be the separate Edit Modpacks and
 * Vanilla Versions GUIs into a single browse-and-manage surface with hero-card layout,
 * type + status filtering, and free-text search.
 *
 * <p>Cards represent four kinds of entries:</p>
 * <ul>
 *     <li><b>Installed modpacks</b> — Uninstall + Edit actions.</li>
 *     <li><b>Available modpacks</b> (from the public manifest) — Install action.</li>
 *     <li><b>Installed vanilla versions</b> — Uninstall.</li>
 *     <li><b>Available vanilla versions</b> (from the Mojang manifest, filtered by type)
 *         — Install.</li>
 * </ul>
 *
 * <p>Cards reuse the main-menu hero-card visual: image area on top with the same procedural
 * gradient logic ({@link MCLauncherMainGui#applyDynamicBackground}), then logo + name + chips
 * + status + action buttons below. Cards are noticeably smaller than the main-menu version
 * (300×content vs 360×content) so 3-4 fit per row on a typical window width.</p>
 */
public class MCLauncherGameLibraryGui extends MCLauncherAbstractGui
{
    // ===== FXML — top bar =====
    @SuppressWarnings( "unused" ) @FXML MFXTextField searchField;
    @SuppressWarnings( "unused" ) @FXML MFXComboBox< String > typeFilter;
    @SuppressWarnings( "unused" ) @FXML MFXComboBox< String > statusFilter;
    @SuppressWarnings( "unused" ) @FXML MFXComboBox< String > sortFilter;

    // ===== FXML — pagination bar =====
    @SuppressWarnings( "unused" ) @FXML Label paginationRangeLabel;
    @SuppressWarnings( "unused" ) @FXML Label backgroundFetchLabel;
    // Dedicated spinner + label shown while a card-grid rebuild is gathering data off the FX
    // thread (notably a cold Mojang vanilla-manifest fetch). Kept separate from
    // backgroundFetchLabel, which install / uninstall handlers own for their own status text —
    // a filter change mid-install must not clear "Installing…".
    @SuppressWarnings( "unused" ) @FXML HBox loadingIndicator;
    @SuppressWarnings( "unused" ) @FXML LoadingIndicator loadingSpinner;
    @SuppressWarnings( "unused" ) @FXML Label paginationPageLabel;
    @SuppressWarnings( "unused" ) @FXML MFXButton prevPageBtn;
    @SuppressWarnings( "unused" ) @FXML MFXButton nextPageBtn;
    @SuppressWarnings( "unused" ) @FXML MFXComboBox< Integer > pageSizeFilter;

    // ===== FXML — card grid =====
    /** Active import-in-progress card, prepended to the FlowPane during any
     *  Modrinth / future CurseForge import so the user can see at a glance
     *  that work is happening. Null when no import is in flight. Lives
     *  outside the filter/sort pipeline — always shown at position 0 of
     *  the FlowPane regardless of which page or filter the user is on, so
     *  the user can't accidentally hide an active import by changing the
     *  view. */
    @SuppressWarnings( "unused" ) @FXML ScrollPane libraryScrollPane;
    @SuppressWarnings( "unused" ) @FXML FlowPane cardList;
    private ImportProgressCard activeImportCard;

    // ===== FXML — bottom bar =====
    @SuppressWarnings( "unused" ) @FXML MFXTextField urlAddField;
    @SuppressWarnings( "unused" ) @FXML MFXButton urlAddBtn;
    @SuppressWarnings( "unused" ) @FXML MFXButton importZipBtn;
    @SuppressWarnings( "unused" ) @FXML MFXButton importPrismBtn;
    @SuppressWarnings( "unused" ) @FXML MFXButton editorBtn;
    @SuppressWarnings( "unused" ) @FXML MFXButton hostingManifestBtn;
    @SuppressWarnings( "unused" ) @FXML MFXButton returnBtn;

    // ===== FXML — announcement banner =====
    @SuppressWarnings( "unused" ) @FXML Label announcement;
    @SuppressWarnings( "unused" ) @FXML RowConstraints announcementRow;
    @SuppressWarnings( "unused" ) @FXML javafx.scene.layout.VBox bannerStack;

    /** End-of-life banner at the top of {@link #bannerStack}. */
    private EndOfLifeBanner endOfLifeBanner;

    @SuppressWarnings( "unused" ) @FXML Label helpBtn;
    @SuppressWarnings( "unused" ) @FXML Label offlineLabel;

    // Filter options exposed in the dropdowns: stable ids, shown through FilterOptionLabels
    // as localized labels. Strings rather than enum so FXML/MFX can bind them directly.
    private static final String TYPE_ALL              = "all";
    private static final String TYPE_MODPACKS         = "modpacks";
    private static final String TYPE_VANILLA_RELEASE  = "vanilla.release";
    private static final String TYPE_VANILLA_SNAPSHOT = "vanilla.snapshot";
    private static final String TYPE_VANILLA_BETA     = "vanilla.beta";
    private static final String TYPE_VANILLA_ALPHA    = "vanilla.alpha";
    // Loader-version filters — show all available Forge / NeoForge /
    // Fabric / Cleanroom versions as installable "empty modpacks".
    // Picking one and clicking Install writes a real local manifest
    // (under imported-manifests/) so the result is a normal editable
    // modpack.
    private static final String TYPE_FORGE_VERSIONS    = "forge";
    private static final String TYPE_NEOFORGE_VERSIONS = "neoforge";
    private static final String TYPE_FABRIC_VERSIONS   = "fabric";
    private static final String TYPE_CLEANROOM_VERSIONS = "cleanroom";

    /** Shared prefix of the TYPE_VANILLA_* ids. */
    private static final String TYPE_VANILLA_PREFIX = "vanilla.";

    private static final String STATUS_ALL         = "all";
    private static final String STATUS_INSTALLED   = "installed";
    private static final String STATUS_AVAILABLE   = "available";

    // Sort options. "Default" preserves the collectEntries grouping
    // (installed kinds first, then available, with vanilla/loader catalogs
    // in their upstream-fetched order). The play-stat / update-log sorts
    // are only meaningful for MODPACK_INSTALLED entries; other kinds are
    // treated as "never played" / "no update history" and sort to the
    // bottom while preserving their relative order via stable sort.
    private static final String SORT_DEFAULT      = "default";
    private static final String SORT_NAME_AZ      = "nameAz";
    private static final String SORT_NAME_ZA      = "nameZa";
    private static final String SORT_RELEASE_DATE = "releaseDate";
    private static final String SORT_LAST_PLAYED  = "lastPlayed";
    private static final String SORT_MOST_PLAYED  = "mostPlayed";
    private static final String SORT_RECENT_UPDATE = "recentUpdate";

    /** Page-size ladder. Bumped past the original 20/40/60 once {@link LibraryCard}
     *  picked up the same pool + bind pattern as the main menu's hero card — the
     *  per-card scene-graph cost is paid once per slot for the lifetime of the
     *  GUI instance, so even the 96-pack page is responsive. The 1.21 NeoForge
     *  release alone has ~30 versions, so the Forge/NeoForge/Fabric loader-version
     *  filters routinely produce pages that benefit from the larger sizes. */
    private static final List< Integer > PAGE_SIZES = List.of( 24, 48, 72, 96 );
    /** Default page size, bumped from 20 → 48 alongside the card-pool rollout
     *  so the typical installed library (and the new loader-version filters)
     *  fits on one page without paging. */
    private static final int DEFAULT_PAGE_SIZE = 48;

    /** Filter / sort / search / pagination state. Same VM type the home screen
     *  uses (see {@link MCLauncherMainGui#vm}); this controller's listeners
     *  drive {@code "type"} / {@code "status"} dimensions in addition to the
     *  shared search / sort / page state. */
    private final LibraryViewModel vm = new LibraryViewModel( DEFAULT_PAGE_SIZE, 120 );

    /** Filter-key strings used by the listeners + the rebuildCards reads.
     *  Local to this controller because the dimension set differs per screen
     *  (Browse adds {@code "status"} on top of the home screen's filters). */
    private static final String FILTER_TYPE   = "type";
    private static final String FILTER_STATUS = "status";

    /** Pool of constructed-but-not-currently-displayed {@link LibraryCard}
     *  instances. {@link #rebuildCards()} pulls from here on each rebuild and
     *  returns any unused cards back to it, so the per-card scene-graph
     *  allocation + CSS-apply cost is paid once per slot for the lifetime of
     *  the library GUI instead of once per rebuild. Matches the pattern used
     *  by {@link MCLauncherMainGui#cardPool}, sized for the much larger pages
     *  the loader-version filters can produce.
     *
     *  <p>ArrayDeque is fine here: rebuildCards always runs on the FX thread,
     *  so no synchronization is needed.</p> */
    private final CardPool< LibraryCard > cardPool = new CardPool<>();

    /** Monotonic counter bumped on every {@link #rebuildCards} call (FX thread only). A worker's
     *  result is rendered only if its captured generation still matches, so a burst of filter /
     *  search changes renders just the latest and stale gathers are dropped. */
    private int rebuildGeneration = 0;

    /** Grace period before {@link #rebuildCards} reveals its loading spinner. Warm rebuilds finish
     *  faster than this and never flash it; only genuinely slow gathers (cold manifest fetch) do. */
    private static final long REBUILD_SPINNER_DELAY_MS = 150;

    /**
     * Constructs the Game Library GUI bound to the supplied JavaFX {@link Stage}, loading its
     * FXML scene via the {@link MCLauncherAbstractGui} base class.
     *
     * @param stage the JavaFX stage that hosts this screen
     *
     * @throws IOException if the FXML scene resource cannot be loaded
     */
    public MCLauncherGameLibraryGui( Stage stage ) throws IOException {
        super( stage );
    }

    /**
     * {@inheritDoc}
     *
     * @return the classpath-relative path to this screen's FXML resource
     */
    @Override
    String getSceneFxmlPath() { return "gui/gameLibraryGUI.fxml"; }

    /**
     * {@inheritDoc}
     *
     * @return the short, user-facing scene name ("Browse") used for window-title / navigation
     */
    @Override
    String getSceneName() { return LocalizationManager.get( "browse.navbar.title" ); }

    /**
     * {@inheritDoc}
     *
     * @return the help topic anchored to this screen ({@link HelpTopic#BROWSE_LIBRARY})
     */
    @Override
    HelpTopic getHelpTopic() { return HelpTopic.BROWSE_LIBRARY; }

    /**
     * Shows the end-of-life banner and the announcement banner (the edit-modpacks announcement text,
     * since this screen takes over that role) from the current announcement values, and sizes their
     * row. Safe to call again on the JavaFX thread.
     */
    private void applyAnnouncementBanners()
    {
        if ( endOfLifeBanner != null ) {
            endOfLifeBanner.refresh();
        }
        String announcementText = AnnouncementManager.getAnnouncementModpacksEdit();
        boolean shown = announcementText != null && !announcementText.isEmpty();
        double height = shown ? 40 : 0;
        announcement.setText( shown ? announcementText : "" );
        announcement.setVisible( shown );
        announcement.setMinHeight( height );
        announcement.setPrefHeight( height );
        announcement.setMaxHeight( height );
        EndOfLifeBanner.sizeRow( endOfLifeBanner, announcementRow, width -> height );
    }

    /**
     * {@inheritDoc}
     *
     * <p>Wires up every interactive control on the Browse screen: the type / status / sort
     * filters and the free-text search field (all feeding {@link #vm}), the pagination controls,
     * the add-by-URL / import / editor / hosting-manifest / return buttons, the announcement
     * banner, and the help button. Also pre-warms the per-pack mod-filename cache on a worker so
     * the first search keystroke stays responsive. The view-model's rebuild callback is wired
     * last so the initial filter / sort seeding doesn't trigger a premature rebuild — the first
     * paint is driven by {@link #afterShow()}.</p>
     */
    @Override
    void setup()
    {
        stage.setOnCloseRequest( windowEvent -> {
            windowEvent.consume();
            LauncherCore.closeApp();
        } );

        // Banners: the end-of-life notice above the announcement, re-rendered once the
        // background announcement check settles.
        endOfLifeBanner = EndOfLifeBanner.attach( bannerStack );
        applyAnnouncementBanners();
        EndOfLifeBanner.whenAnnouncementsChecked( this::applyAnnouncementBanners );

        // Filters
        typeFilter.setConverter( FilterOptionLabels.converter( FilterOptionLabels.TYPE ) );
        statusFilter.setConverter( FilterOptionLabels.converter( FilterOptionLabels.STATUS ) );
        sortFilter.setConverter( FilterOptionLabels.converter( FilterOptionLabels.SORT ) );
        typeFilter.setItems( FXCollections.observableArrayList(
                TYPE_ALL, TYPE_MODPACKS,
                TYPE_VANILLA_RELEASE, TYPE_VANILLA_SNAPSHOT,
                TYPE_VANILLA_BETA, TYPE_VANILLA_ALPHA,
                TYPE_FORGE_VERSIONS, TYPE_NEOFORGE_VERSIONS, TYPE_FABRIC_VERSIONS,
                TYPE_CLEANROOM_VERSIONS ) );
        typeFilter.selectItem( TYPE_ALL );
        vm.setFilter( FILTER_TYPE, TYPE_ALL );
        typeFilter.setOnAction( e -> vm.setFilter( FILTER_TYPE, typeFilter.getValue() ) );

        statusFilter.setItems( FXCollections.observableArrayList(
                STATUS_ALL, STATUS_INSTALLED, STATUS_AVAILABLE ) );
        statusFilter.selectItem( STATUS_INSTALLED );
        vm.setFilter( FILTER_STATUS, STATUS_INSTALLED );
        statusFilter.setOnAction( e -> vm.setFilter( FILTER_STATUS, statusFilter.getValue() ) );

        // Sort filter — labels mirror the main menu's so users learn one
        // vocabulary across screens. Last/Most-Played and Recently-Updated
        // are only meaningful for MODPACK_INSTALLED entries; vanilla / loader
        // catalogs degrade to "no play history" / "no update timestamp" and
        // sink to the bottom while keeping their natural intra-kind order.
        sortFilter.setItems( FXCollections.observableArrayList(
                SORT_DEFAULT, SORT_NAME_AZ, SORT_NAME_ZA, SORT_RELEASE_DATE,
                SORT_LAST_PLAYED, SORT_MOST_PLAYED, SORT_RECENT_UPDATE ) );
        sortFilter.selectItem( SORT_DEFAULT );
        vm.setSortKey( SORT_DEFAULT );
        sortFilter.setOnAction( e -> vm.setSortKey( sortFilter.getValue() ) );

        // Search — VM debounces internally so a rapid burst of keystrokes
        // coalesces into one rebuild rather than firing per character.
        searchField.textProperty().addListener( ( obs, oldVal, newVal ) -> vm.setSearchQuery( newVal ) );

        // These two fields use promptText only — they have no floatingText label,
        // so we disable MaterialFX's floating-text feature entirely. Without this,
        // the skin still allocates and paints an empty plate in the top-left corner
        // (driven by the `:floating` pseudo-class flipping on focus / content state)
        // and the UI shows a ghost label that doesn't go anywhere.
        searchField.setFloatMode( io.github.palexdev.materialfx.enums.FloatMode.DISABLED );
        SearchFields.decorate( searchField );
        urlAddField.setFloatMode( io.github.palexdev.materialfx.enums.FloatMode.DISABLED );

        // Wire the navbar help button — same pattern as the other screens with a
        // declared helpBtn in FXML. MCLauncherGuiWindow.injectHelpButton sees this
        // exists and skips the corner-overlay fallback.
        if ( helpBtn != null ) {
            helpBtn.setOnMouseClicked( e -> MCLauncherHelpWindow.show( getHelpTopic() ) );
            helpBtn.setCursor( javafx.scene.Cursor.HAND );
            TooltipManager.install( helpBtn, LocalizationManager.get( "tooltip.common.help" ) );
        }

        OfflineIndicator.applyTo( offlineLabel );

        // Pagination controls
        pageSizeFilter.setItems( FXCollections.observableArrayList( PAGE_SIZES ) );
        pageSizeFilter.selectItem( DEFAULT_PAGE_SIZE );
        pageSizeFilter.setOnAction( e -> {
            Integer selected = pageSizeFilter.getValue();
            if ( selected != null ) vm.setPageSize( selected );
        } );
        IconButtons.decorate( prevPageBtn, LauncherIcons.PREVIOUS,
                              LocalizationManager.get( "main.pagination.prevPage" ) );
        IconButtons.decorate( nextPageBtn, LauncherIcons.NEXT,
                              LocalizationManager.get( "main.pagination.nextPage" ) );
        prevPageBtn.setOnAction( e -> vm.prevPage() );
        nextPageBtn.setOnAction( e -> vm.nextPage() );

        // Wire VM rebuild callback last so the initial setFilter / setSortKey
        // calls above don't cause a rebuild before setup finishes — the
        // explicit rebuildCards() done at the end of setup() does the first paint.
        vm.setOnStateChanged( this::rebuildCards );

        // Pre-warm the mod-filename cache on a worker so the first
        // "search-by-mod" keystroke doesn't hit cold packModsMatch
        // for every installed pack on the FX thread. Each cold lookup
        // is a listFiles + lowercase loop — fast individually but
        // adds up across 20+ packs into a perceptible hitch on first
        // type. Backgrounded here so setup() returns immediately.
        SystemUtilities.spawnNewTask( () -> {
            for ( GameModPack p : GameModPackManager.getInstalledModPacks() ) {
                if ( p == null ) continue;
                String root = p.getPackRootFolder();
                if ( root == null ) continue;
                prewarmModFilenameCache( root );
            }
        } );

        // URL "Add" → classify the URL, then either install (Mica manifest) or
        // route to the platform-specific import preview dialog (Modrinth /
        // CurseForge). Flips the button into an "Adding…" / "Checking…" state
        // while the work is in flight — without this affordance the click looks
        // like nothing happened, since the work can take 5-30 seconds for a
        // direct manifest install and an extra round-trip for the API-backed
        // preview.
        final String urlAddDefaultText = urlAddBtn.getText();
        urlAddBtn.setDisable( AnnouncementManager.getDisableModpacksEdit() );
        urlAddBtn.setOnAction( e -> {
            String url = urlAddField.getText();
            if ( url == null || url.isBlank() ) {
                return;
            }
            urlAddField.clear();
            urlAddBtn.setDisable( true );
            urlAddField.setDisable( true );

            com.micatechnologies.minecraft.launcher.game.modpack.import_.ModpackImportClassifier.Classification c =
                    com.micatechnologies.minecraft.launcher.game.modpack.import_.ModpackImportClassifier.classify( url );

            switch ( c.source() ) {
                case MODRINTH -> {
                    urlAddBtn.setText( LocalizationManager.get( "browse.urlAdd.checking" ) );
                    handleModrinthImport( url, c.slug(), c.versionId(),
                                           urlAddDefaultText );
                }
                case CURSEFORGE -> {
                    urlAddBtn.setText( LocalizationManager.get( "browse.urlAdd.checking" ) );
                    handleCurseForgeImport( url, c.slug(), c.versionId(),
                                             urlAddDefaultText );
                }
                case TECHNIC -> {
                    urlAddBtn.setText( LocalizationManager.get( "browse.urlAdd.checking" ) );
                    handleTechnicImport( url, c.slug(), urlAddDefaultText );
                }
                default -> {
                    // MICA / UNKNOWN — existing path. UNKNOWN falls through to
                    // installModPackByURL which surfaces the usual "couldn't fetch
                    // manifest" error if the URL really wasn't anything we recognize.
                    urlAddBtn.setText( LocalizationManager.get( "browse.urlAdd.adding" ) );
                    SystemUtilities.spawnNewTask( () -> {
                        try {
                            GameModPackManager.installModPackByURL( url );
                        }
                        finally {
                            GUIUtilities.JFXPlatformRun( () -> {
                                urlAddBtn.setText( urlAddDefaultText );
                                urlAddBtn.setDisable( AnnouncementManager.getDisableModpacksEdit() );
                                urlAddField.setDisable( false );
                                rebuildCards();
                            } );
                        }
                    } );
                }
            }
        } );

        // Modpack Editor
        editorBtn.setOnAction( e -> SystemUtilities.spawnNewTask( () -> {
            try { MCLauncherGuiController.goToModPackEditorGui(); }
            catch ( IOException ex ) {
                Logger.logError( LocalizationManager.get( "log.gameLibrary.openEditorFailed" ) );
                Logger.logThrowable( ex );
            }
        } ) );

        // Import-by-ZIP — reverses the Export as ZIP action from the detail
        // modal. Picks a .zip via FileChooser, validates it carries the
        // mica-export marker, then extracts contents + registers the embedded
        // manifest through the standard installModPackByURL path.
        importZipBtn.setDisable( AnnouncementManager.getDisableModpacksEdit() );
        importZipBtn.setOnAction( e -> {
            javafx.stage.FileChooser fc = new javafx.stage.FileChooser();
            fc.setTitle( LocalizationManager.get( "dialog.fileChooser.importModpackZip.title" ) );
            fc.getExtensionFilters().add(
                    new javafx.stage.FileChooser.ExtensionFilter(
                            LocalizationManager.get( "dialog.fileChooser.micaModpackZip.filter" ),
                            "*.zip" ) );
            java.io.File zip = fc.showOpenDialog( stage );
            if ( zip == null ) return;
            final String zipPath = zip.getAbsolutePath();
            importZipBtn.setDisable( true );
            String defaultText = importZipBtn.getText();
            importZipBtn.setText( LocalizationManager.get( "browse.urlAdd.checking" ) );

            // Match the Modrinth / Technic UX: surface an in-flight import
            // placeholder card immediately so the user sees activity while
            // extraction (potentially slow for GB-scale packs with worlds)
            // chugs through.
            beginImport( zip.getName() );
            SystemUtilities.spawnNewTask( () -> {
                try {
                    String resultUrl = com.micatechnologies.minecraft.launcher.game.modpack.import_
                            .ModpackZipImporter.importZip( new java.io.File( zipPath ) );
                    // Technic server-pack imports land with an empty
                    // Minecraft version + loader URL — surface that the
                    // user needs to edit those before launching so Play
                    // doesn't just silently fail later.
                    boolean isTechnicServer = resultUrl != null
                            && resultUrl.contains( "/technic-server-" );
                    GUIUtilities.JFXPlatformRun( () -> {
                        if ( isTechnicServer ) {
                            NotificationManager.success(
                                    LocalizationManager.get( "notification.import.technicServer.title" ),
                                    LocalizationManager.get( "notification.import.technicServer.body" ) );
                        }
                        else {
                            NotificationManager.success(
                                    LocalizationManager.get( "notification.import.complete.title" ),
                                    LocalizationManager.get( "notification.import.complete.body" ) );
                        }
                    } );
                }
                catch ( com.micatechnologies.minecraft.launcher.game.modpack.import_
                                .ModpackZipImporter.ImportException ie ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.gameLibrary.zipImportFailed", ie.getMessage() ) );
                    NotificationManager.error(
                            LocalizationManager.get( "notification.import.failed.title" ),
                            ie.getMessage() );
                }
                catch ( Throwable t ) {
                    Logger.logErrorSilent( LocalizationManager.format( "log.gameLibrary.zipImportUnexpected", t.getMessage() ) );
                    Logger.logThrowable( t );
                    NotificationManager.error(
                            LocalizationManager.get( "notification.import.unexpected.title" ),
                            LocalizationManager.get( "notification.import.unexpected.body" ) );
                }
                finally {
                    endImport();
                    GUIUtilities.JFXPlatformRun( () -> {
                        importZipBtn.setText( defaultText );
                        importZipBtn.setDisable( AnnouncementManager.getDisableModpacksEdit() );
                    } );
                }
            } );
        } );

        // Import a MultiMC / Prism Launcher instance folder. Generates a
        // Mica manifest with packImportedSkipSync=true and copies the
        // instance's .minecraft/ contents into the new pack folder.
        importPrismBtn.setDisable( AnnouncementManager.getDisableModpacksEdit() );
        importPrismBtn.setOnAction( e -> {
            javafx.stage.DirectoryChooser dc = new javafx.stage.DirectoryChooser();
            dc.setTitle( LocalizationManager.get( "dialog.dirChooser.importPrism.title" ) );
            File instanceDir = dc.showDialog( stage );
            if ( instanceDir == null ) return;
            final String dirPath = instanceDir.getAbsolutePath();
            importPrismBtn.setDisable( true );
            String prismDefaultText = importPrismBtn.getText();
            importPrismBtn.setText( LocalizationManager.get( "browse.urlAdd.checking" ) );
            beginImport( instanceDir.getName() );
            SystemUtilities.spawnNewTask( () -> {
                try {
                    com.micatechnologies.minecraft.launcher.game.modpack.import_
                            .PrismInstanceImporter.importInstance( new File( dirPath ) );
                    NotificationManager.success(
                            LocalizationManager.get( "notification.import.prism.success.title" ),
                            LocalizationManager.format(
                                    "notification.import.prism.success.body",
                                    instanceDir.getName() ) );
                }
                catch ( com.micatechnologies.minecraft.launcher.game.modpack.import_
                        .PrismInstanceImporter.ImportException ie ) {
                    NotificationManager.warn(
                            LocalizationManager.get( "notification.import.prism.failed.title" ),
                            ie.getMessage() );
                }
                catch ( Throwable t ) {
                    Logger.logErrorSilent( LocalizationManager.format( "log.gameLibrary.prismImportUnexpected",
                                                   t.getClass().getSimpleName(), t.getMessage() ) );
                    NotificationManager.warn(
                            LocalizationManager.get( "notification.import.prism.failed.title" ),
                            LocalizationManager.get( "notification.import.unexpected.body" ) );
                }
                finally {
                    endImport();
                    GUIUtilities.JFXPlatformRun( () -> {
                        importPrismBtn.setText( prismDefaultText );
                        importPrismBtn.setDisable( AnnouncementManager.getDisableModpacksEdit() );
                    } );
                }
            } );
        } );

        // Hosting manifest export — same flow as the old Edit Packs screen
        hostingManifestBtn.setOnAction( e -> {
            javafx.stage.FileChooser fc = new javafx.stage.FileChooser();
            fc.setTitle( LocalizationManager.get( "dialog.fileChooser.saveHostingManifest.title" ) );
            fc.setInitialFileName( "installable.json" );
            fc.getExtensionFilters().add(
                    new javafx.stage.FileChooser.ExtensionFilter(
                            LocalizationManager.get( "dialog.fileChooser.json.filter" ), "*.json" ) );
            File file = fc.showSaveDialog( stage );
            if ( file == null ) {
                return;
            }
            SystemUtilities.spawnNewTask( () -> {
                try {
                    List< String > urls = GameModPackManager.getInstalledModPackURLs();
                    JsonObject manifest = new JsonObject();
                    JsonArray available = new JsonArray();
                    for ( String u : urls ) {
                        available.add( u );
                    }
                    manifest.add( ModPackConstants.AVAILABLE_PACKS_MANIFEST_LIST_KEY, available );
                    String json = com.micatechnologies.minecraft.launcher.utilities.JSONUtilities
                            .getPrettyGson().toJson( manifest );
                    java.nio.file.Files.writeString( file.toPath(), json,
                                                     java.nio.charset.StandardCharsets.UTF_8 );
                    GUIUtilities.JFXPlatformRun( () -> hostingManifestBtn.setText( LocalizationManager.get( "browse.hostingManifest.saved" ) ) );
                    SystemUtilities.spawnNewTask( () -> {
                        try { Thread.sleep( 2000 ); }
                        catch ( InterruptedException ignored ) {}
                        GUIUtilities.JFXPlatformRun(
                                () -> hostingManifestBtn.setText( LocalizationManager.get( "browse.hostingManifest.label" ) ) );
                    } );
                }
                catch ( Exception ex ) {
                    Logger.logError( LocalizationManager.format( "log.gameLibrary.hostingManifestFailed", ex.getMessage() ) );
                }
            } );
        } );

        // Return
        returnBtn.setOnAction( e -> SystemUtilities.spawnNewTask( () -> {
            try { MCLauncherGuiController.goToMainGui(); }
            catch ( IOException ex ) {
                Logger.logError( LocalizationManager.get( "log.gameLibrary.returnMainFailed" ) );
                Logger.logThrowable( ex );
            }
        } ) );
    }

    /**
     * {@inheritDoc}
     *
     * <p>Builds the initial card grid (off-thread gather, FX-thread render), installs smooth
     * scrolling, surfaces the "loading available packs" affordance and schedules a re-render if
     * the startup background available-modpacks fetch is still in flight, and installs the
     * cross-platform keyboard shortcuts plus the Cmd/Ctrl+F search-focus filter.</p>
     */
    @Override
    void afterShow()
    {
        // Build the initial card list. rebuildCards() now gathers its data on a worker thread and
        // renders on the FX thread, surfacing the bottom-bar loading spinner if the gather is slow
        // (e.g. a cold Mojang vanilla-manifest fetch). The Browse chrome therefore paints instantly
        // instead of the FX thread freezing on that fetch and showing a blank gray screen.
        rebuildCards();

        // Apply smooth-scroll behavior to the card grid. Matches the main menu's
        // feel so users get a consistent scroll experience across the two
        // hero-card screens.
        SmoothScroll.install( libraryScrollPane );

        // If the startup-time background available-modpacks fetch is still in flight,
        // surface the same "Loading available packs…" affordance the main menu uses and
        // re-render the card grid the moment the future completes — that's when any
        // available-modpack cards that weren't ready on first paint can merge into the
        // list. Before this gate, collectEntries blocked the FX thread waiting for the
        // future, which stalled the Library screen for seconds on a cold network.
        java.util.concurrent.CompletableFuture< Void > availableFuture =
                GameModPackManager.getAvailableFetchFuture();
        if ( availableFuture != null && !availableFuture.isDone() ) {
            backgroundFetchLabel.setVisible( true );
            backgroundFetchLabel.setManaged( true );
            availableFuture.whenComplete( ( v, t ) -> GUIUtilities.JFXPlatformRun( () -> {
                backgroundFetchLabel.setVisible( false );
                backgroundFetchLabel.setManaged( false );
                rebuildCards();
            } ) );
        }

        // Cross-platform shortcuts: Settings / Browse / Editor / Home / Help.
        KeyboardShortcutManager.installGlobalShortcuts( scene, this::getHelpTopic );

        // Cmd/Ctrl+F focuses the search field.
        scene.addEventFilter( javafx.scene.input.KeyEvent.KEY_PRESSED, ev -> {
            if ( ev.isShortcutDown() && !ev.isAltDown() && !ev.isShiftDown()
                    && ev.getCode() == javafx.scene.input.KeyCode.F ) {
                ev.consume();
                if ( searchField != null ) searchField.requestFocus();
            }
        } );
    }

    /**
     * {@inheritDoc}
     *
     * <p>Disposes the view-model's search-debounce timer so a last-instant keystroke can't fire a
     * rebuild against this torn-down controller. Filter listeners die with the scene and need no
     * explicit teardown.</p>
     */
    @Override
    void cleanup() {
        // Late async work (the available-packs fetch, a slow gather) checks this before
        // rebuilding cards on a torn-down screen.
        disposed = true;
        // Filter listeners die with the scene, but the VM's search-debounce timer
        // doesn't — dispose it so a last-instant keystroke can't fire a rebuild on
        // this torn-down controller.
        vm.dispose();
    }

    // =========================================================================================
    //  Add-by-URL platform-import helpers (Modrinth / CurseForge)
    // =========================================================================================

    /**
     * Fetches the Modrinth project metadata via their (free) v2 API, shows a
     * preview confirmation dialog, and — on confirm — kicks off the actual
     * import. v1 stubs the import action; the dialog itself, the API fetch,
     * and the URL classification scaffolding ship now so users get
     * recognizable feedback instead of a generic "not a manifest" error.
     *
     * @param originalUrl       the full URL the user pasted, echoed in the preview dialog
     * @param slug              the Modrinth project slug parsed from the URL
     * @param versionId         the specific Modrinth version id parsed from the URL, or
     *                          {@code null} to fetch the project's latest version
     * @param urlAddDefaultText the add-button's idle label, restored once the fetch settles
     */
    private void handleModrinthImport( String originalUrl,
                                        String slug,
                                        String versionId,
                                        String urlAddDefaultText )
    {
        SystemUtilities.spawnNewTask( () -> {
            com.micatechnologies.minecraft.launcher.game.modpack.import_.ModrinthClient.ProjectSummary summary
                    = com.micatechnologies.minecraft.launcher.game.modpack.import_.ModrinthClient
                            .fetchProject( slug, versionId );
            GUIUtilities.JFXPlatformRun( () -> resetUrlControls( urlAddDefaultText ) );

            if ( summary == null ) {
                NotificationManager.error(
                        LocalizationManager.get( "notification.import.modrinth.failed.title" ),
                        LocalizationManager.get( "notification.import.modrinth.failed.body" ) );
                return;
            }

            String preview = buildModrinthPreview( originalUrl, summary );
            int choice = GUIUtilities.showQuestionMessageMultiline(
                    LocalizationManager.get( "dialog.import.modrinth.title" ),
                    LocalizationManager.get( "dialog.import.modrinth.header" ),
                    preview,
                    LocalizationManager.get( "dialog.import.modrinth.button.continue" ),
                    LocalizationManager.get( "dialog.button.cancel" ),
                    stage );
            if ( choice != 1 ) return;

            // Show the in-flight placeholder card in the Library FlowPane so
            // the user sees activity happening even before the second
            // confirmation dialog comes up. Status is updated as the flow
            // moves through download → translate → install.
            String packTitle = summary.title() != null
                    ? summary.title()
                    : LocalizationManager.get( "dialog.importConfirm.fallbackName" );
            Logger.logStd( LocalizationManager.format( "log.gameLibrary.modrinthConfirmedPreview", slug, packTitle ) );
            beginImport( packTitle );
            try {
                runModrinthImportFlow( summary, slug );
            }
            finally {
                Logger.logStd( LocalizationManager.format( "log.gameLibrary.modrinthFlowEnded", slug ) );
                endImport();
            }
        } );
    }

    /**
     * Step-2 of the Modrinth import flow. The user confirmed they want to
     * proceed from the project-level preview — now we download the
     * {@code .mrpack} archive, parse its {@code modrinth.index.json}, show
     * a second confirmation dialog with the actual mod list, and only on
     * THAT confirmation do we write the translated Mica manifest and call
     * into the regular {@code installModPackByURL} pipeline.
     *
     * <p>The two-step confirmation is deliberate: the project page can
     * misrepresent what the pack actually contains (or change after the
     * user looked), so we make the second confirmation show the
     * authoritative file list from the archive itself. After that point
     * the user has explicitly approved every mod we're about to download.</p>
     *
     * @param summary the project summary fetched in step-1, carrying the latest version's file
     *                references and project icon URL
     * @param slug    the Modrinth project slug, used to name the translated local manifest
     */
    private void runModrinthImportFlow(
            com.micatechnologies.minecraft.launcher.game.modpack.import_.ModrinthClient.ProjectSummary summary,
            String slug )
    {
        var version = summary.latestVersion();
        if ( version == null || version.files() == null || version.files().isEmpty() ) {
            NotificationManager.error(
                    LocalizationManager.get( "notification.import.modrinth.fileUnavailable.title" ),
                    LocalizationManager.get( "notification.import.modrinth.fileUnavailable.body" ) );
            return;
        }
        // Pick the primary file (the .mrpack); skip non-primary entries
        // (server-pack variants, sometimes shipped alongside).
        String mrpackUrl = null;
        for ( var fileRef : version.files() ) {
            if ( fileRef.primary() && fileRef.url() != null && !fileRef.url().isBlank() ) {
                mrpackUrl = fileRef.url();
                break;
            }
        }
        // Fallback: take the first file if no primary flag is set.
        if ( mrpackUrl == null ) {
            mrpackUrl = version.files().get( 0 ).url();
        }
        if ( mrpackUrl == null || !mrpackUrl.toLowerCase( java.util.Locale.ROOT ).endsWith( ".mrpack" ) ) {
            NotificationManager.error(
                    LocalizationManager.get( "notification.import.modrinth.archiveMissing.title" ),
                    LocalizationManager.get( "notification.import.modrinth.archiveMissing.body" ) );
            return;
        }

        // Notification for the long-running download phase. The .mrpack itself
        // is usually 1–20 MB but the Forge installer fetch + SHA happen in the
        // same call so the user sees one "Preparing import…" until both finish.
        NotificationManager.info(
                LocalizationManager.get( "notification.import.preparing.title" ),
                LocalizationManager.get( "notification.import.preparing.body" ) );
        updateImportStatus( LocalizationManager.get( "library.import.modrinth.downloading" ) );

        final String finalMrpackUrl = mrpackUrl;
        com.micatechnologies.minecraft.launcher.game.modpack.import_.MrpackImporter.Result result;
        try {
            // Hand the Modrinth project icon URL through so the imported
            // manifest's packLogoURL points at real CDN imagery rather than
            // a bundled-default placeholder. Falls through to default when
            // Modrinth's API didn't return an icon for the project.
            result = com.micatechnologies.minecraft.launcher.game.modpack.import_.MrpackImporter
                    .importMrpack( finalMrpackUrl, slug, summary.iconUrl() );
        }
        catch ( com.micatechnologies.minecraft.launcher.game.modpack.import_.MrpackImporter.ImportException ie ) {
            NotificationManager.error( LocalizationManager.get( "notification.import.failed.title" ), ie.getMessage() );
            return;
        }

        updateImportStatus( LocalizationManager.get( "library.import.waitingConfirmation" ) );

        // Step-2 confirmation on the FX thread — shows the actual mod list
        // pulled from the .mrpack so the user confirms against authoritative
        // content rather than the Modrinth project page (which may have
        // moved on / had a different version). The dialog's showAndWait
        // blocks the FX thread; we use a CompletableFuture so this worker
        // thread blocks on the result without busy-spinning.
        com.micatechnologies.minecraft.launcher.game.modpack.import_.MrpackImporter.Result finalResult = result;
        java.util.concurrent.CompletableFuture< Boolean > dialogResult = new java.util.concurrent.CompletableFuture<>();
        GUIUtilities.JFXPlatformRun( () -> {
            try {
                boolean answer = MCLauncherImportConfirmDialog.showAndAwait(
                        stage,
                        finalResult.index().name,
                        finalResult.index().versionId,
                        finalResult.index() );
                dialogResult.complete( answer );
            }
            catch ( Throwable t ) {
                dialogResult.completeExceptionally( t );
            }
        } );
        boolean confirmed;
        try {
            confirmed = dialogResult.get();
        }
        catch ( Exception ex ) {
            Logger.logWarningSilent( LocalizationManager.format( "log.gameLibrary.importConfirmFailed", ex.getMessage() ) );
            return;
        }
        if ( !confirmed ) {
            // User cancelled — translated manifest stays on disk so a
            // retry is fast, but we don't add the pack to the installed
            // list. The cached file is small (a few KB JSON) and a future
            // cleanup pass can reap untouched imported-manifests if the
            // directory ever gets noisy.
            return;
        }

        // Confirmed — hand the file:// URL to the standard installer.
        Logger.logStd( LocalizationManager.format( "log.gameLibrary.modrinthConfirmedModList",
                               finalResult.localManifestUrl() ) );
        NotificationManager.info(
                LocalizationManager.get( "notification.browse.importStarting.title" ),
                LocalizationManager.get( "notification.browse.importStarting.body" ) );
        updateImportStatus( LocalizationManager.get( "library.import.addingToLibrary" ) );
        try {
            com.micatechnologies.minecraft.launcher.game.modpack.GameModPackManager
                    .installModPackByURL( finalResult.localManifestUrl() );
            Logger.logStd( LocalizationManager.format( "log.gameLibrary.modrinthInstallReturned",
                                                       finalResult.localManifestUrl() ) );
            GUIUtilities.JFXPlatformRun( () -> {
                // rebuildCards happens automatically in endImport() — no need
                // to call it here, since endImport will also clear the
                // in-progress placeholder and the freshly-installed pack
                // appears in its sorted slot.
                NotificationManager.success(
                        LocalizationManager.get( "notification.browse.importComplete.title" ),
                        LocalizationManager.get( "notification.browse.importComplete.body" ) );
            } );
        }
        catch ( Throwable t ) {
            Logger.logErrorSilent( LocalizationManager.format( "log.gameLibrary.modrinthInstallFailed", t.getMessage() ) );
            Logger.logThrowable( t );
            NotificationManager.error(
                    LocalizationManager.get( "notification.browse.installFailed.title" ),
                    LocalizationManager.get( "notification.browse.installFailed.body" ) );
        }
    }

    /**
     * CurseForge counterpart. Their Core API requires a key (not free /
     * publicly distributable), so v1 can't fetch project metadata for the
     * preview — the dialog shows what we can derive from the URL alone and
     * tells the user the supported workaround.
     *
     * @param originalUrl       the full URL the user pasted, echoed in the preview dialog and
     *                          opened in the browser on confirm
     * @param slug              the CurseForge project slug parsed from the URL
     * @param fileId            the specific CurseForge file id parsed from the URL, or
     *                          {@code null} if the URL didn't carry one
     * @param urlAddDefaultText the add-button's idle label, restored once the dialog dismisses
     */
    private void handleCurseForgeImport( String originalUrl,
                                          String slug,
                                          String fileId,
                                          String urlAddDefaultText )
    {
        // Quick FX-thread continuation since there's no network round-trip to
        // wait on. spawnNewTask anyway for symmetry with the Modrinth path.
        SystemUtilities.spawnNewTask( () -> {
            GUIUtilities.JFXPlatformRun( () -> resetUrlControls( urlAddDefaultText ) );

            String preview = buildCurseForgePreview( originalUrl, slug, fileId );
            int choice = GUIUtilities.showQuestionMessageMultiline(
                    LocalizationManager.get( "dialog.import.curseforge.title" ),
                    LocalizationManager.get( "dialog.import.curseforge.header" ),
                    preview,
                    LocalizationManager.get( "dialog.import.curseforge.button.openPage" ),
                    LocalizationManager.get( "dialog.button.cancel" ),
                    stage );
            if ( choice == 1 ) {
                try {
                    java.awt.Desktop.getDesktop().browse( java.net.URI.create( originalUrl ) );
                }
                catch ( Throwable t ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.gameLibrary.curseforgeOpenFailed", t.getMessage() ) );
                }
            }
        } );
    }

    /**
     * Technic counterpart. Mirrors {@link #handleCurseForgeImport}: the
     * Technic Platform API ({@code api.technicpack.net}) gates anonymous
     * clients with a 401 (their edge bot protection is strict), and we
     * don't want to ship a User-Agent that impersonates the official
     * Technic Launcher. So we recognize Technic URLs, surface a clear
     * "we can't auto-import this" message, and offer to open the
     * project page in the user's browser instead.
     *
     * <p>If a future iteration wires up Solder API support (per-pack
     * author-hosted endpoints with no edge gating) or a user-supplied
     * Technic Platform API key, this handler is the place to swap out
     * the dialog for the real import flow.</p>
     *
     * @param originalUrl       the full URL the user pasted, echoed in the preview dialog
     * @param slug              the Technic modpack slug parsed from the URL, used to build the
     *                          website project URL opened on confirm
     * @param urlAddDefaultText the add-button's idle label, restored once the dialog dismisses
     */
    private void handleTechnicImport( String originalUrl, String slug, String urlAddDefaultText )
    {
        SystemUtilities.spawnNewTask( () -> {
            GUIUtilities.JFXPlatformRun( () -> resetUrlControls( urlAddDefaultText ) );

            String preview = buildTechnicPreview( originalUrl, slug );
            int choice = GUIUtilities.showQuestionMessageMultiline(
                    LocalizationManager.get( "dialog.import.technic.title" ),
                    LocalizationManager.get( "dialog.import.technic.header" ),
                    preview,
                    LocalizationManager.get( "dialog.import.technic.button.openPage" ),
                    LocalizationManager.get( "dialog.button.cancel" ),
                    stage );
            if ( choice == 1 ) {
                // The classifier matches both technicpack.net (the website)
                // and api.technicpack.net (the platform API). Always send
                // the user to the website form — opening the API URL in a
                // browser would dump JSON, not a usable page.
                String websiteUrl = "https://www.technicpack.net/modpack/"
                        + ( slug != null ? slug : "" );
                try {
                    java.awt.Desktop.getDesktop().browse( java.net.URI.create( websiteUrl ) );
                }
                catch ( Throwable t ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.gameLibrary.technicOpenFailed", t.getMessage() ) );
                }
            }
        } );
    }

    /** Restores the urlAdd field + button to their idle state. Called from
     *  both platform-import paths since both need this cleanup regardless of
     *  whether the user clicked Import or Cancel.
     *
     *  @param urlAddDefaultText the add-button's idle label to restore */
    private void resetUrlControls( String urlAddDefaultText )
    {
        urlAddBtn.setText( urlAddDefaultText );
        urlAddBtn.setDisable( AnnouncementManager.getDisableModpacksEdit() );
        urlAddField.setDisable( false );
    }

    /** Renders the Modrinth project summary as the preview-dialog body text.
     *  Multi-line on purpose — uses {@link GUIUtilities#showQuestionMessageMultiline}.
     *
     *  @param originalUrl the full URL the user pasted, appended at the end of the preview
     *  @param s           the fetched Modrinth project summary to describe
     *  @return the assembled multi-line preview body */
    private String buildModrinthPreview( String originalUrl,
            com.micatechnologies.minecraft.launcher.game.modpack.import_.ModrinthClient.ProjectSummary s )
    {
        StringBuilder sb = new StringBuilder();
        sb.append( s.title() != null
                ? s.title()
                : LocalizationManager.get( "preview.modrinth.unnamedProject" ) ).append( '\n' );
        if ( s.description() != null && !s.description().isBlank() ) {
            sb.append( '\n' ).append( s.description().trim() ).append( '\n' );
        }
        sb.append( '\n' ).append( LocalizationManager.get( "preview.modrinth.sourceLabel" ) );
        if ( s.slug() != null ) sb.append( " (" ).append( s.slug() ).append( ")" );
        sb.append( '\n' );
        if ( s.latestVersion() != null ) {
            var v = s.latestVersion();
            if ( v.versionNumber() != null ) {
                sb.append( LocalizationManager.format( "preview.modrinth.versionLabel",
                                                       v.versionNumber() ) ).append( '\n' );
            }
            if ( v.minecraftVersions() != null && !v.minecraftVersions().isEmpty() ) {
                sb.append( LocalizationManager.format( "preview.modrinth.minecraftLabel",
                                                       String.join( ", ", v.minecraftVersions() ) ) )
                  .append( '\n' );
            }
            if ( v.loaders() != null && !v.loaders().isEmpty() ) {
                sb.append( LocalizationManager.format( "preview.modrinth.loaderLabel",
                                                       String.join( ", ", v.loaders() ) ) )
                  .append( '\n' );
            }
            // Deliberately don't surface v.files().size() here: a Modrinth version's
            // "files" array typically has ONE primary entry (the .mrpack archive),
            // plus sometimes a server-pack variant. The actual mod list lives
            // INSIDE the .mrpack archive's modrinth.index.json, which we don't
            // fetch until import time. Showing "1 file" mid-preview reads as
            // "this pack contains 1 mod", which is wrong — better to leave the
            // mod count off the preview entirely than to mislead.
        }
        sb.append( '\n' ).append( LocalizationManager.format( "preview.urlLabel", originalUrl ) );
        return sb.toString();
    }

    /** CurseForge preview text. We can't fetch project metadata without an API
     *  key, so the dialog is purely advisory + a one-click out to the
     *  project page on cfwidget / curseforge.com itself.
     *
     *  @param originalUrl the full URL the user pasted, appended at the end of the preview
     *  @param slug        the CurseForge project slug, or {@code null} if unknown
     *  @param fileId      the CurseForge file id, or {@code null}/blank if not present in the URL
     *  @return the assembled multi-line preview body */
    private String buildCurseForgePreview( String originalUrl, String slug, String fileId )
    {
        StringBuilder sb = new StringBuilder();
        sb.append( LocalizationManager.get( "preview.curseforge.detected" ) ).append( '\n' );
        sb.append( '\n' );
        sb.append( LocalizationManager.get( "preview.curseforge.sourceLabel" ) );
        if ( slug != null ) sb.append( " (" ).append( slug ).append( ")" );
        sb.append( '\n' );
        if ( fileId != null && !fileId.isBlank() ) {
            sb.append( LocalizationManager.format( "preview.curseforge.fileIdLabel", fileId ) )
              .append( '\n' );
        }
        sb.append( '\n' );
        sb.append( LocalizationManager.get( "preview.curseforge.note" ) );
        sb.append( '\n' ).append( '\n' )
          .append( LocalizationManager.format( "preview.urlLabel", originalUrl ) );
        return sb.toString();
    }

    /** Technic preview text. Similar to the CurseForge variant — we can't
     *  fetch project metadata without either an API key or impersonating
     *  the official Technic Launcher, neither of which this launcher is
     *  willing to do, so the dialog is informational + a one-click out to
     *  the project page on technicpack.net.
     *
     *  @param originalUrl the full URL the user pasted, appended at the end of the preview
     *  @param slug        the Technic modpack slug, or {@code null} if unknown
     *  @return the assembled multi-line preview body */
    private String buildTechnicPreview( String originalUrl, String slug )
    {
        StringBuilder sb = new StringBuilder();
        sb.append( LocalizationManager.get( "preview.technic.detected" ) ).append( '\n' );
        sb.append( '\n' );
        sb.append( LocalizationManager.get( "preview.technic.sourceLabel" ) );
        if ( slug != null ) sb.append( " (" ).append( slug ).append( ")" );
        sb.append( '\n' );
        sb.append( '\n' );
        sb.append( LocalizationManager.get( "preview.technic.note" ) );
        sb.append( '\n' ).append( '\n' );
        sb.append( LocalizationManager.get( "preview.technic.step1" ) ).append( '\n' );
        sb.append( LocalizationManager.get( "preview.technic.step2" ) ).append( '\n' );
        sb.append( LocalizationManager.get( "preview.technic.step3" ) );
        sb.append( '\n' ).append( '\n' )
          .append( LocalizationManager.format( "preview.urlLabel", originalUrl ) );
        return sb.toString();
    }

    // =========================================================================================
    //  Card list assembly
    // =========================================================================================

    /** Rebuilds the FlowPane's card list from current filter + search + pagination state.
     *  Called on filter changes, search-text changes, page changes, and after install /
     *  uninstall actions complete. Must run on the FX thread. */
    /** Set by {@link #cleanup()}; late async callbacks check it before rebuilding. */
    private volatile boolean disposed = false;

    /**
     * Rebuilds the card grid for the current filter / search / sort selection.
     *
     * <p>Gathering entries can touch cold network manifests — most notably the Mojang vanilla
     * version manifest via {@link VanillaVersionManager#getAllVersions()}, which downloads on
     * first use. That used to run on the FX thread (this method was synchronous and the initial
     * build marshalled it straight onto the FX thread), freezing rendering for ~1 s and showing
     * a blank gray screen on the first Browse navigation. Now the data-gathering phase
     * ({@link #collectEntries}, search filtering, sorting) runs on a worker thread and only the
     * scene-graph mutation ({@link #renderEntries}) runs on the FX thread, so navigation paints
     * the chrome instantly and the grid fills in once the data is ready.</p>
     *
     * <p>A {@link #rebuildGeneration} guard drops stale results, so a burst of filter / search
     * changes only renders the latest. The {@link #loadingIndicator} spinner is revealed only if
     * the gather runs longer than {@value #REBUILD_SPINNER_DELAY_MS} ms — warm rebuilds (every
     * keystroke and filter flip once the manifests are cached) finish well under that and show
     * nothing, so they stay flicker-free and feel instant.</p>
     *
     * <p>Safe to call from the FX thread (all current callers do); the worker hop and the
     * FX-thread render are arranged internally.</p>
     */
    private void rebuildCards()
    {
        if ( disposed ) {
            return;
        }
        final int gen = ++rebuildGeneration;
        final String type    = vm.getStringFilter( FILTER_TYPE,   TYPE_ALL );
        final String status  = vm.getStringFilter( FILTER_STATUS, STATUS_INSTALLED );
        final String search  = vm.getSearchQuery().trim().toLowerCase( Locale.ROOT );
        final String sortSel = vm.getSortKey().isEmpty() ? SORT_DEFAULT : vm.getSortKey();

        // Only reveal the loading affordance if this rebuild is actually slow (e.g. a cold
        // manifest fetch). The common warm rebuild completes before this fires and never flashes
        // the spinner. Superseded rebuilds (newer gen) skip the reveal.
        PauseTransition spinnerReveal = new PauseTransition( Duration.millis( REBUILD_SPINNER_DELAY_MS ) );
        spinnerReveal.setOnFinished( ev -> {
            if ( gen == rebuildGeneration ) {
                setRebuildLoadingVisible( true );
            }
        } );
        spinnerReveal.play();

        SystemUtilities.spawnNewTask( () -> {
            // ---- Worker thread: gather + filter + sort. No scene-graph access here. ----
            List< LibraryEntry > entries = collectEntries( type, status );
            if ( !search.isEmpty() ) {
                // Match displayName OR any mod filename inside the pack's mods/ folder. Lets the
                // user find "the pack with the Create mod" by typing "create". The mod-filename
                // cache (a ConcurrentHashMap) is populated lazily per pack — safe to read here.
                entries.removeIf( e -> {
                    if ( e.displayName.toLowerCase( Locale.ROOT ).contains( search ) ) return false;
                    if ( e.pack != null ) {
                        return !packModsMatch( e.pack, search );
                    }
                    return true;
                } );
            }
            sortEntries( entries, sortSel );

            // ---- FX thread: render the slice. ----
            GUIUtilities.JFXPlatformRun( () -> {
                spinnerReveal.stop();
                if ( gen != rebuildGeneration || disposed ) {
                    return; // superseded by a newer rebuild, or the screen is gone
                }
                renderEntries( entries, type, status, search );
                setRebuildLoadingVisible( false );
            } );
        } );
    }

    /** FX-thread scene-graph mutation half of {@link #rebuildCards}: clamps pagination over the
     *  already-gathered {@code entries}, recycles the visible cards, and rebuilds the FlowPane's
     *  current page. Must run on the FX thread.
     *
     *  @param entries the gathered, filtered and sorted entries to page over
     *  @param type    the active type filter, forwarded to {@link #buildEmptyState} when empty
     *  @param status  the active status filter, forwarded to {@link #buildEmptyState} when empty
     *  @param search  the active lowercased search needle, forwarded to {@link #buildEmptyState}
     *                 when empty */
    private void renderEntries( List< LibraryEntry > entries, String type, String status, String search )
    {
        // Pagination math is owned by the VM — clamps currentPage in-range and
        // returns the list-slice indices.
        LibraryViewModel.PageBounds bounds = vm.clampAndSlice( entries.size() );

        // Update pagination UI labels + enable state
        updatePaginationControls( bounds );

        // Recycle currently-displayed cards back to the pool before clearing
        // the FlowPane, so the next pass can pull them out and rebind to the
        // new entry set instead of constructing fresh ones. Non-card children
        // (ImportProgressCard, empty-state Label) are skipped by the cast
        // guard in CardPool.recycleAll.
        cardPool.recycleAll( cardList.getChildren(), LibraryCard.class );
        cardList.getChildren().clear();
        // Active import card always shows first regardless of filter / page —
        // see field doc on activeImportCard. Persists across rebuildCards
        // calls triggered by the user fiddling with filters during an
        // import so the work-in-flight indicator stays visible.
        if ( activeImportCard != null ) {
            cardList.getChildren().add( activeImportCard );
        }
        if ( entries.isEmpty() ) {
            if ( activeImportCard == null ) {
                cardList.getChildren().add( buildEmptyState( type, status, search ) );
            }
            return;
        }
        for ( int i = bounds.startIdx(); i < bounds.endIdx(); i++ ) {
            LibraryCard card = cardPool.acquireOrNull();
            if ( card == null ) {
                card = new LibraryCard( entries.get( i ) );
            }
            else {
                card.bind( entries.get( i ) );
            }
            cardList.getChildren().add( card );
        }
    }

    /** Toggles the dedicated card-grid loading spinner + label in the bottom bar. Must run on the
     *  FX thread. Independent of {@link #backgroundFetchLabel} so install / uninstall status text
     *  isn't clobbered by a concurrent grid rebuild.
     *
     *  @param visible {@code true} to show the spinner + label, {@code false} to hide them */
    private void setRebuildLoadingVisible( boolean visible )
    {
        if ( loadingIndicator == null ) {
            return;
        }
        loadingIndicator.setVisible( visible );
        loadingIndicator.setManaged( visible );
        // Toggle the indicator itself too, not just its container, so its own state matches.
        if ( loadingSpinner != null ) {
            loadingSpinner.setVisible( visible );
        }
    }

    // =========================================================================================
    //  Import-in-progress card (placeholder shown in the FlowPane during a modpack import)
    // =========================================================================================

    /**
     * Placeholder card prepended to the Library FlowPane while a modpack
     * import is in flight. Same dimensions and visual chrome as
     * {@link LibraryCard} so it slots into the grid cleanly — pulsing
     * spinner in the image-area position, pack name as the heading, and
     * a status line below that the import flow updates as it progresses
     * through download → translate → install.
     *
     * <p>Lives in the GUI layer only — the importer is unaware of it and
     * doesn't need a cancellation token (status updates only). Adding a
     * real cancel button would need cancellation plumbing through the
     * importer's network calls, which is a follow-up rather than a v1
     * scope item.</p>
     */
    private final class ImportProgressCard extends VBox
    {
        // Match LibraryCard's footprint so the placeholder slots cleanly into
        // the FlowPane next to the real cards — initial draft used the
        // main-menu hero card's 360x150 which looked oversized next to the
        // browse-view's 300x110 layout.
        private static final double CARD_WIDTH  = 300;
        private static final double IMAGE_HEIGHT = 110;

        /** Live status line under the pack name, updated as the import progresses through
         *  download → translate → install via {@link #setStatus(String)}. */
        private final Label statusLabel;

        /**
         * Builds the placeholder card with a spinner over the themed gradient image area, the
         * pack name as the heading, and an initial "preparing" status line.
         *
         * @param packName the in-flight pack's display name; a localized default is used when
         *                 {@code null} or blank
         */
        ImportProgressCard( String packName )
        {
            getStyleClass().add( "heroCardShell" );
            setPrefWidth( CARD_WIDTH );
            setMinWidth( CARD_WIDTH );
            setMaxWidth( CARD_WIDTH );
            setSpacing( 0 );

            // Top half: themed gradient + indeterminate spinner overlay.
            StackPane imageBox = new StackPane();
            imageBox.getStyleClass().add( "heroCardImage" );
            imageBox.setPrefHeight( IMAGE_HEIGHT );
            imageBox.setMinHeight( IMAGE_HEIGHT );
            imageBox.setMaxHeight( IMAGE_HEIGHT );
            Rectangle clip = ShapeScale.round( new Rectangle( CARD_WIDTH, IMAGE_HEIGHT ), ShapeScale.LARGE );
            clip.heightProperty().bind( imageBox.heightProperty() );
            clip.widthProperty().bind( imageBox.widthProperty() );
            imageBox.setClip( clip );

            Region bgLayer = new Region();
            bgLayer.getStyleClass().add( "heroBackgroundDefaultForge" );

            LoadingIndicator spinner = new LoadingIndicator();
            spinner.setPrefSize( 56, 56 );

            imageBox.getChildren().addAll( bgLayer, spinner );

            // Bottom: pack name + live status line.
            VBox info = new VBox( 6 );
            info.getStyleClass().add( "heroCardBody" );
            info.setAlignment( Pos.CENTER );
            info.setPadding( new Insets( 18, 16, 16, 16 ) );
            VBox.setVgrow( info, Priority.ALWAYS );

            Label nameLabel = new Label( packName == null || packName.isBlank()
                    ? LocalizationManager.get( "library.import.defaultName" ) : packName );
            nameLabel.getStyleClass().addAll( "heading-h2", "heroCardTitle" );
            nameLabel.setWrapText( true );
            nameLabel.setAlignment( Pos.CENTER );
            nameLabel.setMaxWidth( Double.MAX_VALUE );

            statusLabel = new Label( LocalizationManager.get( "library.import.preparing" ) );
            statusLabel.getStyleClass().add( "subtle" );
            statusLabel.setWrapText( true );
            statusLabel.setAlignment( Pos.CENTER );
            statusLabel.setMaxWidth( Double.MAX_VALUE );
            statusLabel.getStyleClass().add( "type-label-small" );

            info.getChildren().addAll( nameLabel, statusLabel );

            getChildren().addAll( imageBox, info );
        }

        /** Updates the status line. Must be called from the FX thread; the
         *  three {@code beginImport}/{@code updateImportStatus}/{@code endImport}
         *  helpers below take care of that for the worker-thread callers.
         *
         *  @param text the new status text; ignored when {@code null} or blank */
        void setStatus( String text )
        {
            if ( text != null && !text.isBlank() ) {
                statusLabel.setText( text );
            }
        }
    }

    /** Creates + inserts the import-in-progress card. Safe to call from
     *  any thread; FX work is dispatched via JFXPlatformRun.
     *
     *  @param packName the in-flight pack's display name shown on the placeholder card */
    private void beginImport( String packName )
    {
        GUIUtilities.JFXPlatformRun( () -> {
            activeImportCard = new ImportProgressCard( packName );
            rebuildCards();
        } );
    }

    /** Updates the active import card's status line. No-op if no import is
     *  currently in flight.
     *
     *  @param status the new status text to display on the active import card */
    private void updateImportStatus( String status )
    {
        GUIUtilities.JFXPlatformRun( () -> {
            if ( activeImportCard != null ) activeImportCard.setStatus( status );
        } );
    }

    /** Tears down the import-in-progress card and re-renders the FlowPane
     *  so the freshly-installed pack appears in its sorted slot. */
    private void endImport()
    {
        GUIUtilities.JFXPlatformRun( () -> {
            activeImportCard = null;
            rebuildCards();
        } );
    }

    /** Shows the bottom-bar background-fetch status with {@code text}, replacing
     *  whatever the FXML preset says. Safe from any thread. Pass {@code null}
     *  (or call {@link #hideBackgroundStatus()}) to dismiss. Used by
     *  install / uninstall handlers so refresh work happens silently in the
     *  background instead of the launcher swapping to a full-screen
     *  progress GUI.
     *
     *  @param text the status text to show; {@code null} is treated as an empty string */
    private void showBackgroundStatus( String text )
    {
        GUIUtilities.JFXPlatformRun( () -> {
            if ( backgroundFetchLabel == null ) return;
            backgroundFetchLabel.setText( text != null ? text : "" );
            backgroundFetchLabel.setVisible( true );
            backgroundFetchLabel.setManaged( true );
        } );
    }

    /** Hides the bottom-bar background-fetch status. Safe from any thread. */
    private void hideBackgroundStatus()
    {
        GUIUtilities.JFXPlatformRun( () -> {
            if ( backgroundFetchLabel == null ) return;
            backgroundFetchLabel.setVisible( false );
            backgroundFetchLabel.setManaged( false );
        } );
    }

    /** Updates the pagination bar's text labels and button enable state for the current page
     *  state. Called from {@link #rebuildCards} after the visible slice is computed.
     *
     *  @param bounds the computed page bounds (start / end indices, total items, total pages) */
    private void updatePaginationControls( LibraryViewModel.PageBounds bounds )
    {
        int currentPage = vm.getCurrentPage();
        if ( bounds.totalItems() == 0 ) {
            paginationRangeLabel.setText( LocalizationManager.get( "browse.pagination.empty" ) );
            paginationPageLabel.setText( LocalizationManager.format( "main.pagination.pageOfPages", 1, 1 ) );
        }
        else {
            paginationRangeLabel.setText( LocalizationManager.format(
                    "main.pagination.range", bounds.startIdx() + 1, bounds.endIdx(), bounds.totalItems() ) );
            paginationPageLabel.setText( LocalizationManager.format(
                    "main.pagination.pageOfPages", currentPage, bounds.totalPages() ) );
        }
        prevPageBtn.setDisable( currentPage <= 1 );
        nextPageBtn.setDisable( currentPage >= bounds.totalPages() );
    }

    /** Collects entries from the GameModPackManager + VanillaVersionManager according to the
     *  current type filter. Status filtering happens in here too so we don't allocate cards
     *  we're just going to discard.
     *
     *  @param type   the active type filter (one of the {@code TYPE_*} constants)
     *  @param status the active status filter (one of the {@code STATUS_*} constants)
     *  @return the gathered, status-filtered entries in collection order (installed kinds first,
     *          then available, with vanilla / loader catalogs in upstream order) */
    private List< LibraryEntry > collectEntries( String type, String status )
    {
        List< LibraryEntry > out = new ArrayList<>();
        boolean wantInstalled = !STATUS_AVAILABLE.equals( status );
        boolean wantAvailable = !STATUS_INSTALLED.equals( status );
        boolean wantModpacks  = TYPE_ALL.equals( type ) || TYPE_MODPACKS.equals( type );
        // Vanilla rows are shown for TYPE_ALL and any TYPE_VANILLA_*
        // filter — NOT for the loader-version filters, which want a
        // focused list of just that loader's versions.
        boolean wantVanilla   = TYPE_ALL.equals( type )
                || type != null && type.startsWith( TYPE_VANILLA_PREFIX );
        // Loader-version rows fire only when the user explicitly
        // picks that filter. They're not included in TYPE_ALL because
        // the combined list would be enormous (~50 vanilla releases
        // + ~150 Forge promotions + ~100 NeoForge + ~50 Fabric) and
        // not what a "show me everything" search wants.
        String wantLoaderType = loaderTypeFor( type );

        // Installed modpacks
        if ( wantModpacks && wantInstalled ) {
            for ( GameModPack pack : GameModPackManager.getInstalledModPacks() ) {
                out.add( LibraryEntry.installedModpack( pack ) );
            }
        }
        // Available manifest modpacks (those not yet installed). Pull the rich GameModPack
        // objects so we have access to packLogoURL for the card's logo image. Use the
        // non-blocking accessor — on a cold launch the background available-packs fetch
        // may still be in flight, and the FX thread must not stall on it. The controller
        // wires a re-render to that future's completion, so any cards missing on first
        // paint show up automatically once the fetch settles.
        if ( wantModpacks && wantAvailable ) {
            List< GameModPack > available = GameModPackManager.getAvailableModPacksIfReady();
            List< String > installedFriendly = new ArrayList<>();
            for ( GameModPack pack : GameModPackManager.getInstalledModPacks() ) {
                if ( pack.getFriendlyName() != null ) {
                    installedFriendly.add( pack.getFriendlyName() );
                }
            }
            if ( available != null ) {
                for ( GameModPack availPack : available ) {
                    String friendly = availPack.getFriendlyName();
                    if ( friendly == null || !installedFriendly.contains( friendly ) ) {
                        out.add( LibraryEntry.availableModpack( availPack ) );
                    }
                }
            }
        }

        // Loader versions — Forge / NeoForge / Fabric installable
        // "empty packs". Each entry's install action writes a real
        // manifest under imported-manifests/ and registers it with
        // GameModPackManager, so installed loader packs show up as
        // normal modpacks (under the Modpacks filter) — we never
        // emit a LOADER_INSTALLED entry here, only LOADER_AVAILABLE.
        if ( wantLoaderType != null && wantAvailable ) {
            List< com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.LoaderVersion > versions =
                    switch ( wantLoaderType ) {
                        case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FORGE ->
                                com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.getForgeVersions();
                        case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_NEOFORGE ->
                                com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.getNeoForgeVersions();
                        case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FABRIC ->
                                com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.getFabricVersions();
                        case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_CLEANROOM ->
                                com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.getCleanroomVersions();
                        default -> java.util.Collections.emptyList();
                    };
            int catalogIndex = 0;
            for ( var v : versions ) {
                if ( com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.isInstalled( v ) ) {
                    // The on-disk manifest already exists. It'll
                    // surface under the Modpacks filter through the
                    // normal installed-packs path; don't duplicate it
                    // here as an "available" entry. Still bumps
                    // catalogIndex so the release-date rank reflects
                    // real upstream position, not post-filter position.
                    catalogIndex++;
                    continue;
                }
                out.add( LibraryEntry.availableLoader( v, catalogIndex++ ) );
            }
        }

        // Vanilla versions — installed always come first within their type bucket; available
        // are capped at VANILLA_VISIBLE_CAP to keep the FlowPane snappy.
        if ( wantVanilla ) {
            List< String > installedIds = VanillaVersionManager.getInstalledVersionIds();
            for ( String vanillaType : vanillaTypesFor( type ) ) {
                List< JsonObject > versions = VanillaVersionManager.getVersionsByType( vanillaType );
                if ( versions == null ) {
                    continue;
                }
                // No visible cap any more — pagination handles the slice cost. LibraryEntry
                // construction is cheap (record + small list); the FlowPane only renders the
                // current page's worth of cards.
                for ( JsonObject version : versions ) {
                    String id = version.get( "id" ).getAsString();
                    boolean installed = installedIds.contains( id );
                    if ( installed && wantInstalled ) {
                        out.add( LibraryEntry.installedVanilla( id, version ) );
                    }
                    else if ( !installed && wantAvailable ) {
                        out.add( LibraryEntry.availableVanilla( id, version ) );
                    }
                }
            }
        }
        return out;
    }

    /** Re-orders {@code entries} per the user's selected sort. Stable
     *  sort — entries that tie on the sort key keep their {@link #collectEntries}
     *  order, which already groups by kind (installed, then available) so a
     *  tie-broken "Most Played" list still reads naturally with the modpacks
     *  ahead of the vanilla / loader catalog rows.
     *
     *  <p>{@code SORT_LAST_PLAYED} / {@code SORT_MOST_PLAYED} / {@code SORT_RECENT_UPDATE}
     *  are well-defined only for {@link LibraryEntry.Kind#MODPACK_INSTALLED}; non-modpack
     *  kinds get a sentinel ({@code Long.MIN_VALUE}) so they sink to the bottom
     *  rather than disrupting the intent.</p>
     *
     *  @param entries the entry list to sort in place
     *  @param sortKey the active sort selection (one of the {@code SORT_*} constants);
     *                 {@code SORT_DEFAULT} (or any unrecognized value) leaves the order intact */
    private static void sortEntries( List< LibraryEntry > entries, String sortKey )
    {
        switch ( sortKey ) {
            case SORT_NAME_AZ -> entries.sort( Comparator.comparing(
                    e -> e.displayName.toLowerCase( Locale.ROOT ) ) );
            case SORT_NAME_ZA -> entries.sort( Comparator.comparing(
                    ( LibraryEntry e ) -> e.displayName.toLowerCase( Locale.ROOT ) ).reversed() );
            case SORT_RELEASE_DATE -> entries.sort( Comparator.comparingLong(
                    MCLauncherGameLibraryGui::releaseDateKey ).reversed() );
            case SORT_LAST_PLAYED -> entries.sort( Comparator.comparingLong(
                    MCLauncherGameLibraryGui::lastPlayedKey ).reversed() );
            case SORT_MOST_PLAYED -> entries.sort( Comparator.comparingLong(
                    MCLauncherGameLibraryGui::totalPlayedKey ).reversed() );
            case SORT_RECENT_UPDATE -> entries.sort( Comparator.comparingLong(
                    MCLauncherGameLibraryGui::lastUpdateKey ).reversed() );
            default -> { /* SORT_DEFAULT — keep collectEntries order */ }
        }
    }

    /** Sort key for {@code SORT_LAST_PLAYED}: the pack's last-played timestamp in epoch millis,
     *  or {@link Long#MIN_VALUE} for non-modpack entries so they sink to the bottom.
     *
     *  @param e the entry to derive a key from
     *  @return the last-played epoch-millis key */
    private static long lastPlayedKey( LibraryEntry e )
    {
        if ( e.pack == null ) return Long.MIN_VALUE;
        return e.pack.getLastPlayedMs();
    }

    /** Sort key for {@code SORT_MOST_PLAYED}: the pack's total play time in millis, or
     *  {@link Long#MIN_VALUE} for non-modpack entries so they sink to the bottom.
     *
     *  @param e the entry to derive a key from
     *  @return the total-play-time millis key */
    private static long totalPlayedKey( LibraryEntry e )
    {
        if ( e.pack == null ) return Long.MIN_VALUE;
        return e.pack.getTotalPlayTimeMs();
    }

    /** Sort key for {@code SORT_RECENT_UPDATE}: the pack's newest update-log timestamp in epoch
     *  millis (the log is read newest-first), or {@link Long#MIN_VALUE} for non-modpack entries,
     *  packs with no update history, or on any read failure so they sink to the bottom.
     *
     *  @param e the entry to derive a key from
     *  @return the most-recent-update epoch-millis key */
    private static long lastUpdateKey( LibraryEntry e )
    {
        if ( e.pack == null ) return Long.MIN_VALUE;
        try {
            java.util.List< com.micatechnologies.minecraft.launcher.game.modpack.ModPackUpdateLog.Entry > log
                    = com.micatechnologies.minecraft.launcher.game.modpack.ModPackUpdateLog.readEntries( e.pack );
            if ( log.isEmpty() ) return Long.MIN_VALUE;
            return log.get( 0 ).timestampMs();   // readEntries returns newest-first
        }
        catch ( Exception ignored ) {
            return Long.MIN_VALUE;
        }
    }

    /** Sort key for {@code SORT_RELEASE_DATE}. Uses the eagerly-populated
     *  {@code releaseTimeMs} when available (vanilla + loader entries); for
     *  modpacks the field is {@link Long#MIN_VALUE}, so we fall back to the
     *  installed pack's newest update-log timestamp as the user's release-date
     *  proxy ("if the pack doesn't have a real release date, treat last-updated
     *  as the release date"). Available manifest modpacks fall through both
     *  paths and sink to the bottom. */
    /** Lowercased mod filenames for one pack, with the {@code mods/} folder's modification
     *  time they were read at. */
    private record ModNames( long modsDirModifiedMs, java.util.List< String > names ) { }

    /** Session cache of lowercased mod filenames per pack-root path, for
     *  {@link #packModsMatch}. Populated lazily on first lookup per pack so a Browse view
     *  that never gets searched doesn't pay the filesystem read. An entry is re-read when
     *  the {@code mods/} folder's modification time changes, which adding, removing or
     *  renaming a mod does; before that check, search-by-mod stayed stale for the rest of
     *  the session after any install, update or mod change. */
    private static final java.util.Map< String, ModNames > MOD_FILENAME_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Populates {@link #MOD_FILENAME_CACHE} for the given pack root, re-reading it when the
     *  {@code mods/} folder has changed since the cached read. Runs on a worker during
     *  library setup, ahead of the first search keystroke, so the FX-thread search path is
     *  normally a cache hit.
     *
     *  @param root the pack root folder path to scan; {@code null} is a no-op */
    private static void prewarmModFilenameCache( String root )
    {
        if ( root == null ) return;
        File mods = new File( root, "mods" );
        long modified = mods.lastModified();
        ModNames cached = MOD_FILENAME_CACHE.get( root );
        if ( cached != null && cached.modsDirModifiedMs() == modified ) return;
        java.util.List< String > out = java.util.List.of();
        if ( mods.isDirectory() ) {
            File[] children = mods.listFiles( ( dir, name ) -> name.endsWith( ".jar" )
                                                                || name.endsWith( ".disabled" ) );
            if ( children != null ) {
                out = new java.util.ArrayList<>( children.length );
                for ( File c : children ) out.add( c.getName().toLowerCase( Locale.ROOT ) );
            }
        }
        MOD_FILENAME_CACHE.put( root, new ModNames( modified, out ) );
    }

    /** True iff the pack's {@code mods/} folder contains any file
     *  whose lowercased name contains the lowercased search needle.
     *
     *  @param pack        the pack whose {@code mods/} folder to scan; {@code false} when
     *                     {@code null} or its root folder is unknown
     *  @param lowerNeedle the lowercased search needle to look for in mod filenames
     *  @return {@code true} if any cached mod filename contains the needle */
    private static boolean packModsMatch( GameModPack pack, String lowerNeedle )
    {
        if ( pack == null ) return false;
        String root = pack.getPackRootFolder();
        if ( root == null ) return false;
        prewarmModFilenameCache( root );
        ModNames cached = MOD_FILENAME_CACHE.get( root );
        if ( cached == null ) return false;
        for ( String n : cached.names() ) {
            if ( n.contains( lowerNeedle ) ) return true;
        }
        return false;
    }

    /** Sort key for {@code SORT_RELEASE_DATE}. Uses the eagerly-populated
     *  {@code releaseTimeMs} when available (vanilla + loader entries); for
     *  modpacks the field is {@link Long#MIN_VALUE}, so we fall back to the
     *  installed pack's newest update-log timestamp ({@link #lastUpdateKey}) as
     *  the user's release-date proxy. Available manifest modpacks fall through
     *  both paths and sink to the bottom.
     *
     *  @param e the entry to derive a key from
     *  @return the release-date epoch-millis key */
    private static long releaseDateKey( LibraryEntry e )
    {
        if ( e.releaseTimeMs != Long.MIN_VALUE ) return e.releaseTimeMs;
        return lastUpdateKey( e );
    }

    /** Maps a top-level type filter to the modloader identifier
     *  ({@code ModPackConstants.MOD_LOADER_*}) when one of the
     *  loader-version filters is selected; null otherwise.
     *
     *  @param type the active type filter
     *  @return the {@code ModPackConstants.MOD_LOADER_*} identifier, or {@code null} when the
     *          filter isn't a loader-version filter */
    private static String loaderTypeFor( String type )
    {
        return switch ( type == null ? "" : type ) {
            case TYPE_FORGE_VERSIONS    -> com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FORGE;
            case TYPE_NEOFORGE_VERSIONS -> com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_NEOFORGE;
            case TYPE_FABRIC_VERSIONS   -> com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FABRIC;
            case TYPE_CLEANROOM_VERSIONS -> com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_CLEANROOM;
            default                      -> null;
        };
    }

    /** Maps a top-level type filter to the vanilla-type strings VanillaVersionManager
     *  recognizes. TYPE_ALL gets every type so "Installed" status pulls every installed
     *  vanilla regardless of release / snapshot / beta / alpha.
     *
     *  @param type the active type filter
     *  @return the Mojang vanilla-type strings to gather for that filter; empty when the filter
     *          isn't a vanilla (or all) filter */
    private static List< String > vanillaTypesFor( String type )
    {
        return switch ( type ) {
            case TYPE_VANILLA_RELEASE  -> List.of( "release" );
            case TYPE_VANILLA_SNAPSHOT -> List.of( "snapshot" );
            case TYPE_VANILLA_BETA     -> List.of( "old_beta" );
            case TYPE_VANILLA_ALPHA    -> List.of( "old_alpha" );
            case TYPE_ALL              -> List.of( "release", "snapshot", "old_beta", "old_alpha" );
            default                    -> Collections.emptyList();
        };
    }

    /** Friendly empty-state shown when filter + search produced no matches.
     *
     *  @param type   the active type filter, surfaced in the search-specific sub-message
     *  @param status the active status filter, surfaced in the search-specific sub-message
     *  @param search the active search needle; a non-empty value selects the search-specific
     *                sub-message
     *  @return the empty-state node to drop into the FlowPane */
    private static javafx.scene.Node buildEmptyState( String type, String status, String search )
    {
        VBox box = new VBox( 8 );
        box.setAlignment( Pos.CENTER );
        box.setPrefHeight( 280 );
        Label heading = new Label( LocalizationManager.get( "library.empty.heading" ) );
        heading.getStyleClass().add( "heading-h2" );
        Label sub;
        if ( !search.isEmpty() ) {
            sub = new Label( LocalizationManager.format( "library.empty.sub.search", type, status, search ) );
        }
        else {
            sub = new Label( LocalizationManager.get( "library.empty.sub.noSearch" ) );
        }
        sub.getStyleClass().add( "muted" );
        sub.setWrapText( true );
        sub.setMaxWidth( 480 );
        sub.setTextAlignment( javafx.scene.text.TextAlignment.CENTER );
        box.getChildren().addAll( EmptyStates.badge( search.isEmpty() ? LauncherIcons.BROWSE : LauncherIcons.SEARCH ),
                                  heading, sub );
        return box;
    }

    // =========================================================================================
    //  LibraryEntry — unified data model for one card
    // =========================================================================================

    /**
     * Immutable view-model for a single Browse card. One {@code LibraryEntry} captures everything
     * a {@link LibraryCard} needs to render and act on — its {@link Kind}, display name, chips,
     * status text, the backing {@link GameModPack} / vanilla version / loader version (depending on
     * kind), and a release-date sort key. Instances are produced by the static {@code installed*} /
     * {@code available*} factory methods and never mutated after construction.
     */
    private static final class LibraryEntry
    {
        /** Discriminates which kind of library item a {@link LibraryEntry} represents, driving the
         *  card's chips, badge, action buttons, background, and logo resolution. */
        enum Kind {
                     /** An installed modpack — renders Uninstall + Edit actions and a right-click
                      *  context menu, backed by a live {@link GameModPack}. */
                     MODPACK_INSTALLED,
                     /** A modpack present in the public manifest but not yet installed — renders an
                      *  Install action, backed by the manifest's rich {@link GameModPack}. */
                     MODPACK_AVAILABLE,
                     /** An installed vanilla (Mojang) Minecraft version — renders an Uninstall
                      *  action. */
                     VANILLA_INSTALLED,
                     /** A vanilla Minecraft version available from the Mojang manifest but not yet
                      *  installed — renders an Install action. */
                     VANILLA_AVAILABLE,
                     /** Forge / NeoForge / Fabric version that's available to install as an
                      *  empty modpack. There's no LOADER_INSTALLED counterpart — installed
                      *  loader packs surface through the existing MODPACK_INSTALLED path since
                      *  installation writes a real manifest. */
                     LOADER_AVAILABLE }

        /** Discriminator selecting how the backing card renders + acts. */
        final Kind kind;
        /** User-facing title shown as the card heading and used for name / search sorting. */
        final String displayName;
        /** Short metadata chips (e.g. "Modpack", "Minecraft 1.21", loader name) rendered under
         *  the card title. */
        final List< String > chips;
        /** Status line shown below the chips (e.g. "Installed", "Available", "Released 2024-…"). */
        final String statusText;
        /** Carries the pack reference for BOTH installed and available modpacks now —
         *  available manifest packs are pulled via getAvailableModPacks() returning the rich
         *  GameModPack objects with logo / background URLs, so the card can render a logo
         *  without the friendly-name → URL → install detour. */
        final GameModPack pack;
        /** Mojang version id (e.g. {@code "1.21"}); non-null for both {@code VANILLA_*} kinds. */
        final String vanillaVersionId;   // non-null for VANILLA_*
        /** Raw Mojang manifest entry for the version, carrying {@code type} / {@code releaseTime};
         *  non-null for {@code VANILLA_*} kinds. */
        final JsonObject vanillaInfo;    // non-null for VANILLA_AVAILABLE
        /** Non-null for LOADER_AVAILABLE — carries the (loaderType,
         *  mcVersion, loaderVersion, installerUrl) tuple the install
         *  action needs to write the manifest. */
        final com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.LoaderVersion loaderVersion;
        /** Release date in epoch millis when known, {@link Long#MIN_VALUE} when
         *  not. Populated eagerly for vanilla (from the Mojang manifest's
         *  {@code releaseTime}) and loader entries (synthesised from catalog
         *  index since the upstream version services return newest-first
         *  order but no explicit per-version dates). Installed modpacks fall
         *  back to their newest update-log entry timestamp at sort time
         *  ({@link #lastUpdateKey}); available modpacks have no per-pack date
         *  source so they sink to the bottom of release-date sorts. */
        final long releaseTimeMs;

        /**
         * Canonical all-args constructor. Use the {@code installed*} / {@code available*} static
         * factory methods instead — they assemble the chips / status text appropriate to each kind.
         *
         * @param kind             the entry kind discriminator
         * @param displayName      the card heading / sort name
         * @param chips            the metadata chips rendered under the heading
         * @param statusText       the status line shown below the chips
         * @param pack             the backing modpack for {@code MODPACK_*} kinds, else {@code null}
         * @param vanillaVersionId the Mojang version id for {@code VANILLA_*} kinds, else
         *                         {@code null}
         * @param vanillaInfo      the raw Mojang manifest entry for {@code VANILLA_*} kinds, else
         *                         {@code null}
         * @param loaderVersion    the loader-version tuple for {@code LOADER_AVAILABLE}, else
         *                         {@code null}
         * @param releaseTimeMs    the release date in epoch millis, or {@link Long#MIN_VALUE} when
         *                         unknown
         */
        private LibraryEntry( Kind kind, String displayName, List< String > chips, String statusText,
                              GameModPack pack, String vanillaVersionId, JsonObject vanillaInfo,
                              com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.LoaderVersion loaderVersion,
                              long releaseTimeMs )
        {
            this.kind = kind;
            this.displayName = displayName;
            this.chips = chips;
            this.statusText = statusText;
            this.pack = pack;
            this.vanillaVersionId = vanillaVersionId;
            this.vanillaInfo = vanillaInfo;
            this.loaderVersion = loaderVersion;
            this.releaseTimeMs = releaseTimeMs;
        }

        /**
         * Builds a {@link Kind#MODPACK_INSTALLED} entry for an installed modpack. Adds a "Modpack"
         * chip plus a "Minecraft &lt;version&gt;" chip when the version resolves, and surfaces a
         * "Recently updated" / "Installed" status depending on whether the local pack differs from
         * its hosted manifest.
         *
         * @param pack the installed modpack to wrap
         * @return the assembled installed-modpack entry
         */
        static LibraryEntry installedModpack( GameModPack pack )
        {
            String name = pack.getFriendlyName() != null ? pack.getFriendlyName() : pack.getPackName();
            List< String > chips = new ArrayList<>();
            chips.add( LocalizationManager.get( "library.chip.modpack" ) );
            try {
                String mc = pack.getMinecraftVersion();
                if ( mc != null && !mc.isBlank() ) chips.add( LocalizationManager.format( "library.chip.minecraft", mc ) );
            }
            catch ( Exception ignored ) { /* leave off if not resolvable */ }
            // Packs auto-update on launch and there's no manual update path, so "Update
             // available" was misleading. When the local on-disk pack differs from the
             // hosted manifest we surface that as "Recently updated" to indicate the
             // launcher has fresh metadata cached for the next launch.
            String status = pack.isUpdateAvailable()
                    ? LocalizationManager.get( "library.status.recentlyUpdated" )
                    : LocalizationManager.get( "library.status.installed" );
            return new LibraryEntry( Kind.MODPACK_INSTALLED, name, chips, status, pack, null, null, null,
                                     Long.MIN_VALUE );
        }

        /**
         * Builds a {@link Kind#MODPACK_AVAILABLE} entry for a manifest modpack that isn't installed
         * yet. Same chips as {@link #installedModpack}, with a "from manifest" status line and no
         * release-date key (available modpacks have no per-pack date source).
         *
         * @param pack the available (rich) modpack pulled from the public manifest
         * @return the assembled available-modpack entry
         */
        static LibraryEntry availableModpack( GameModPack pack )
        {
            String name = pack.getFriendlyName() != null ? pack.getFriendlyName() : pack.getPackName();
            List< String > chips = new ArrayList<>();
            chips.add( LocalizationManager.get( "library.chip.modpack" ) );
            try {
                String mc = pack.getMinecraftVersion();
                if ( mc != null && !mc.isBlank() ) chips.add( LocalizationManager.format( "library.chip.minecraft", mc ) );
            }
            catch ( Exception ignored ) { /* leave off if not resolvable */ }
            return new LibraryEntry( Kind.MODPACK_AVAILABLE, name, chips, LocalizationManager.get( "library.status.fromManifest" ),
                                     pack, null, null, null, Long.MIN_VALUE );
        }

        /**
         * Builds a {@link Kind#VANILLA_INSTALLED} entry for an installed vanilla Minecraft version.
         * Adds a "Vanilla" chip plus a prettified release-type chip and an "Installed" status, and
         * eagerly parses the manifest's {@code releaseTime} into the release-date sort key.
         *
         * @param versionId the Mojang version id
         * @param info      the raw Mojang manifest entry for the version
         * @return the assembled installed-vanilla entry
         */
        static LibraryEntry installedVanilla( String versionId, JsonObject info )
        {
            String typeStr = info.has( "type" ) ? info.get( "type" ).getAsString() : "release";
            List< String > chips = new ArrayList<>();
            chips.add( LocalizationManager.get( "library.chip.vanilla" ) );
            chips.add( prettyVanillaType( typeStr ) );
            return new LibraryEntry( Kind.VANILLA_INSTALLED,
                                     LocalizationManager.format( "library.entry.minecraftVersion", versionId ),
                                     chips, LocalizationManager.get( "library.status.installed" ), null, versionId, info, null,
                                     parseReleaseTime( info ) );
        }

        /**
         * Builds a {@link Kind#VANILLA_AVAILABLE} entry for a vanilla version that's listed in the
         * Mojang manifest but not installed. Same chips as {@link #installedVanilla}, with a status
         * of "Released &lt;date&gt;" when a release date is present (else plain "Available") and the
         * parsed release-date sort key.
         *
         * @param versionId the Mojang version id
         * @param info      the raw Mojang manifest entry for the version
         * @return the assembled available-vanilla entry
         */
        static LibraryEntry availableVanilla( String versionId, JsonObject info )
        {
            String typeStr = info.has( "type" ) ? info.get( "type" ).getAsString() : "release";
            List< String > chips = new ArrayList<>();
            chips.add( LocalizationManager.get( "library.chip.vanilla" ) );
            chips.add( prettyVanillaType( typeStr ) );
            String date = info.has( "releaseTime" ) && info.get( "releaseTime" ).getAsString().length() >= 10
                          ? info.get( "releaseTime" ).getAsString().substring( 0, 10 )
                          : "";
            String status = date.isEmpty()
                    ? LocalizationManager.get( "library.status.available" )
                    : LocalizationManager.format( "library.status.released", date );
            return new LibraryEntry( Kind.VANILLA_AVAILABLE,
                                     LocalizationManager.format( "library.entry.minecraftVersion", versionId ),
                                     chips, status, null, versionId, info, null,
                                     parseReleaseTime( info ) );
        }

        /** Loader-version entry. {@code catalogIndex} is the position in the
         *  upstream version-service response (0 = newest); it's converted to a
         *  synthetic release timestamp so {@code SORT_RELEASE_DATE} can put
         *  newer loader builds first without per-version date data, which the
         *  Forge / NeoForge / Fabric services don't expose in their bulk
         *  version listings. */
        static LibraryEntry availableLoader(
                com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.LoaderVersion v,
                int catalogIndex )
        {
            String loaderPretty = switch ( v.loaderType() ) {
                case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FORGE    -> "Forge";
                case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_NEOFORGE -> "NeoForge";
                case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_FABRIC   -> "Fabric";
                case com.micatechnologies.minecraft.launcher.consts.ModPackConstants.MOD_LOADER_CLEANROOM -> "Cleanroom";
                default                                                                                  -> v.loaderType();
            };
            List< String > chips = new ArrayList<>();
            chips.add( loaderPretty );
            chips.add( LocalizationManager.format( "library.chip.minecraft", v.mcVersion() ) );
            // Synthesise a release timestamp from the catalog position. Step by
            // ~1 day per slot so the synthetic dates spread over a reasonable
            // range; anchored at "now" so newest entries sort alongside truly
            // recent real-dated entries (vanilla / modpack updates) when the
            // result set mixes them. Loader-only filters are the common case
            // and the relative ordering within them is what matters most.
            long synthetic = System.currentTimeMillis() - ( catalogIndex * 86_400_000L );
            return new LibraryEntry( Kind.LOADER_AVAILABLE,
                                     loaderPretty + " " + v.loaderVersion(),
                                     chips, LocalizationManager.get( "library.status.installsAsEmpty" ),
                                     null, null, null, v, synthetic );
        }

        /** Parses Mojang's ISO-8601 {@code releaseTime} field into epoch millis.
         *  Returns {@link Long#MIN_VALUE} on missing / unparseable values so
         *  entries without a date sort to the bottom rather than being treated
         *  as 1970-01-01 (which would float them near the top of an ascending
         *  sort or to the bottom of a descending sort by accident). */
        private static long parseReleaseTime( JsonObject info )
        {
            if ( info == null || !info.has( "releaseTime" ) ) return Long.MIN_VALUE;
            try {
                return java.time.OffsetDateTime.parse( info.get( "releaseTime" ).getAsString() )
                        .toInstant().toEpochMilli();
            }
            catch ( Exception ignored ) {
                return Long.MIN_VALUE;
            }
        }

        /**
         * Returns a human-readable label for a vanilla version type (e.g. release,
         * snapshot, old_beta).
         *
         * @param t the raw version-type string
         *
         * @return the display label
         */
        private static String prettyVanillaType( String t )
        {
            return switch ( t ) {
                case "release"   -> "Release";
                case "snapshot"  -> "Snapshot";
                case "old_beta"  -> "Old Beta";
                case "old_alpha" -> "Old Alpha";
                default          -> t;
            };
        }
    }

    // =========================================================================================
    //  LibraryCard — visual representation of one LibraryEntry
    // =========================================================================================

    private final class LibraryCard extends VBox
    {
        private static final double CARD_WIDTH   = 300;
        private static final double IMAGE_HEIGHT = 110;

        /** Current entry — mutated by {@link #bind}. The action-row buttons and
         *  context menu are rebuilt against the new entry on each bind, so
         *  there's no closure-captured reference to leak from a previous bind. */
        private LibraryEntry entry;

        // === Static node tree fields. Built once by the constructor; bind()
        //     mutates their content in place rather than re-creating them. ===
        private final Region bgLayer;
        /** The pack's background image, over {@link #bgLayer}'s gradient. */
        private final PackBackgroundLayer bgImage;
        private final HBox badgeRow;
        private final ImageView logo;
        private final Label name;
        private final HBox chips;
        private final Label status;
        private final HBox actions;

        LibraryCard( LibraryEntry initialEntry )
        {
            getStyleClass().add( "heroCardShell" );
            setPrefWidth( CARD_WIDTH );
            setMinWidth( CARD_WIDTH );
            setMaxWidth( CARD_WIDTH );
            setSpacing( 0 );
            // Same bitmap-cache trick as the main-menu hero cards — keeps scroll lag minimal
            // even with a few hundred cards in the FlowPane. CacheHint.DEFAULT (not SPEED)
            // for the same reason that bit the main menu: SPEED treats the cached bitmap
            // as static and won't refresh when the background image completes its
            // async load, making packs render with just the gradient even when the image
            // is available. DEFAULT lets JavaFX invalidate + re-render on descendant
            // content changes.
            setCache( true );
            setCacheHint( CacheHint.DEFAULT );

            // ----- Image area (procedural gradient via shared main-menu logic) -----
            StackPane imageBox = new StackPane();
            imageBox.getStyleClass().add( "heroCardImage" );
            imageBox.setPrefHeight( IMAGE_HEIGHT );
            imageBox.setMinHeight( IMAGE_HEIGHT );
            imageBox.setMaxHeight( IMAGE_HEIGHT );
            Rectangle imageClip = ShapeScale.round( new Rectangle( CARD_WIDTH, IMAGE_HEIGHT ), ShapeScale.LARGE );
            imageClip.heightProperty().bind( imageBox.heightProperty() );
            imageClip.widthProperty().bind( imageBox.widthProperty() );
            imageBox.setClip( imageClip );

            bgLayer = new Region();
            bgLayer.getStyleClass().add( "heroBackground" );
            bgImage = new PackBackgroundLayer();

            Region imageVeil = new Region();
            imageVeil.getStyleClass().add( "heroCardImageVeil" );

            // Badge row (top-right): a contextual status badge — "Installed" / "Update" / etc.
            // Children are rebuilt per-bind since the badge text/style is entry-specific.
            badgeRow = new HBox( 6 );
            badgeRow.setAlignment( Pos.TOP_RIGHT );
            badgeRow.setPadding( new Insets( 8, 10, 0, 0 ) );

            imageBox.getChildren().addAll( bgLayer, bgImage, imageVeil, badgeRow );

            // ----- Logo overlay (matches main-menu visual) -----
            StackPane logoContainer = new StackPane();
            logoContainer.getStyleClass().add( "heroPackLogoContainer" );
            logoContainer.setMinSize( 56, 56 );
            logoContainer.setMaxSize( 56, 56 );
            logo = new ImageView();
            logo.setFitWidth( 52 );
            logo.setFitHeight( 52 );
            logo.setPreserveRatio( true );
            // 2 px inside the 56 px frame: concentric with its corners.
            Rectangle logoClip = ShapeScale.round( new Rectangle( 52, 52 ), ShapeScale.inner( ShapeScale.MEDIUM, 2 ) );
            logo.setClip( logoClip );
            logoContainer.getChildren().add( logo );
            logoContainer.setTranslateY( -28 );

            // ----- Body (name, chips, status) -----
            VBox info = new VBox( 4 );
            info.getStyleClass().add( "heroCardBody" );
            info.setAlignment( Pos.TOP_LEFT );
            info.setPadding( new Insets( 0, 14, 10, 14 ) );

            name = new Label();
            name.getStyleClass().addAll( "heading-h3", "heroCardTitle" );
            name.setWrapText( true );
            // setWrapText alone is not enough: a Label without a maxWidth defaults
            // to USE_PREF_SIZE, which is its single-line preferred width, and the
            // text gets ellipsised instead of wrapping. Pin maxWidth to the card
            // body's content width (card width minus the body's horizontal
            // padding of 14 px each side) so long pack / loader-version titles
            // like "NeoForge 21.6.0-beta" wrap to two lines instead of being
            // truncated.
            name.setMaxWidth( CARD_WIDTH - 28 );

            chips = new HBox( 6 );
            chips.setAlignment( Pos.CENTER_LEFT );

            status = new Label();
            status.getStyleClass().add( "heroLastPlayedSurface" );

            info.getChildren().addAll( logoContainer, name, chips, status );
            VBox.setVgrow( info, Priority.ALWAYS );

            // ----- Action row -----
            // Children are rebuilt per-bind because buttons + handlers vary by
            // entry kind (Install / Uninstall / Edit, each closing over the
            // active entry). The HBox container itself is reused.
            actions = new HBox( 8 );
            actions.setAlignment( Pos.CENTER_LEFT );
            actions.setPadding( new Insets( 0, 14, 12, 14 ) );

            getChildren().addAll( imageBox, info, actions );
            setCursor( Cursor.HAND );

            // Initial bind so the card has real content by the time the constructor returns.
            bind( initialEntry );
        }

        /**
         * Switches this card to display {@code newEntry}. Updates every per-entry
         * visual element (background gradient + image, logo, badge, name, chips,
         * status text, action row, context menu) but leaves the underlying scene
         * graph intact for reuse across rebuilds.
         *
         * <p>Called by the constructor with the initial entry and again by
         * {@link MCLauncherGameLibraryGui#rebuildCards()} whenever a pooled card
         * is reassigned during page / filter / search changes — keeping the same
         * VBox instance alive saves the per-card scene-graph allocation +
         * CSS-apply cost on every rebuild, which is what makes the larger page
         * sizes (and the new loader-version filters' big result sets) feel
         * responsive.</p>
         */
        void bind( LibraryEntry newEntry )
        {
            this.entry = newEntry;

            // ----- Background -----
            // Clear any prior bind's inline gradient AND the dynamic
            // style classes applyEntryBackground / applyDynamicBackground add
            // (heroBackgroundDefaultVanilla / heroBackgroundDefaultForge) so they
            // don't accumulate across rebinds and bleed previous-entry styling
            // into the new state.
            bgLayer.setStyle( null );
            bgLayer.getStyleClass().removeAll( "heroBackgroundDefaultVanilla",
                                                "heroBackgroundDefaultForge" );
            applyEntryBackground( bgLayer, newEntry );

            // Overlay the pack's real background image on top of the gradient when the
            // image is already on disk (installed packs whose previous launch downloaded
            // the bg, or available packs that happen to have been image-cached for any
            // reason). Browse view doesn't trigger an async download for missing files —
            // it'd be heavy when scrolling through dozens of available packs — so packs
            // without a cached image stay on the gradient. The main-menu card handles the
            // download for installed packs anyway, so the next visit to the library
            // typically has them all on disk. Respects the user-facing
            // Settings → Appearance toggle: when off, gradient-only across the board.
            String bgUrl = null;
            if ( newEntry.pack != null
                    && com.micatechnologies.minecraft.launcher.config.ConfigManager.getShowPackBackgrounds() ) {
                bgUrl = MCLauncherMainGui.resolveBackgroundUrl( newEntry.pack );
            }
            // Decoded off the FX thread at card size; the gradient shows until it arrives.
            bgImage.show( bgUrl );

            // ----- Badge row -----
            badgeRow.getChildren().clear();
            String badge = topBadgeFor( newEntry );
            String badgeStyle = topBadgeStyleFor( newEntry );
            if ( badge != null ) {
                badgeRow.getChildren().add( buildChip( badge, badgeStyle ) );
            }

            // ----- Logo -----
            // Always clear first so a previous bind's image doesn't briefly flash
            // through during the new resolveLogoForEntry's async fetch.
            logo.setImage( null );
            final LibraryEntry capturedEntry = newEntry;
            Image logoImage = resolveLogoForEntry( newEntry, officialImage -> {
                // Pack-identity guard: the card may have been rebound to a
                // different entry while the official-logo download was in
                // flight; ignore the late update in that case so we don't
                // paint over a now-newer entry's logo.
                if ( this.entry == capturedEntry ) {
                    logo.setImage( officialImage );
                    ImageFadeIn.apply( logo );
                }
            } );
            if ( logoImage != null ) {
                logo.setImage( logoImage );
                // Fade the logo in once the bytes arrive — see ImageFadeIn for rationale.
                ImageFadeIn.apply( logo );
            }

            // ----- Body text + chips -----
            name.setText( newEntry.displayName );
            chips.getChildren().clear();
            for ( String chip : newEntry.chips ) {
                chips.getChildren().add( buildChip( chip ) );
            }
            status.setText( newEntry.statusText );

            // ----- Action row -----
            actions.getChildren().clear();
            for ( javafx.scene.Node node : buildActionsFor( newEntry ) ) {
                actions.getChildren().add( node );
            }

            // ----- Context menu -----
            // Only installed modpacks get a right-click menu (open folder, copy
            // invite link, uninstall). Clear any handler from a prior bind first
            // so a recycled card whose previous entry was MODPACK_INSTALLED but
            // is now (say) LOADER_AVAILABLE doesn't keep the old menu wired up.
            setOnContextMenuRequested( null );
            if ( newEntry.kind == LibraryEntry.Kind.MODPACK_INSTALLED && newEntry.pack != null ) {
                final GameModPack ctxPack = newEntry.pack;
                ContextMenu menu = MCLauncherMainGui.buildPackContextMenu(
                        ctxPack, stage,
                        MCLauncherGameLibraryGui.this::showBackgroundStatus,
                        MCLauncherGameLibraryGui.this::hideBackgroundStatus,
                        MCLauncherGameLibraryGui.this::rebuildCards );
                setOnContextMenuRequested( e ->
                        menu.show( this, e.getScreenX(), e.getScreenY() ) );
            }
        }

        /** Top-right badge text — "Installed" / "Available" / "Recently updated". */
        private String topBadgeFor( LibraryEntry entry )
        {
            return switch ( entry.kind ) {
                case MODPACK_INSTALLED  -> ( entry.pack != null && entry.pack.isUpdateAvailable() )
                                           ? LocalizationManager.get( "library.status.recentlyUpdated" )
                                           : LocalizationManager.get( "library.status.installed" );
                case VANILLA_INSTALLED  -> LocalizationManager.get( "library.status.installed" );
                case MODPACK_AVAILABLE  -> LocalizationManager.get( "library.status.available" );
                case VANILLA_AVAILABLE  -> null;  // Status row text already says "Available" / "Released ..."
                case LOADER_AVAILABLE   -> LocalizationManager.get( "library.status.available" );
            };
        }

        /**
         * Returns the CSS style class for the entry's top-corner status badge.
         *
         * @param entry the library entry
         *
         * @return the badge style class
         */
        private String topBadgeStyleFor( LibraryEntry entry )
        {
            return switch ( entry.kind ) {
                case MODPACK_INSTALLED  -> "stat-chip-success";
                case VANILLA_INSTALLED  -> "stat-chip-success";
                // Brand-blue "info" rather than yellow "warn" for Available — yellow + white
                // was a contrast trainwreck in the prior pass.
                case MODPACK_AVAILABLE  -> "stat-chip-info";
                case VANILLA_AVAILABLE  -> "stat-chip-info";
                case LOADER_AVAILABLE   -> "stat-chip-info";
            };
        }

        /** Per-kind action buttons. Returns the action HBox children (buttons). */
        private List< javafx.scene.Node > buildActionsFor( LibraryEntry entry )
        {
            List< javafx.scene.Node > out = new ArrayList<>();
            switch ( entry.kind ) {
                case MODPACK_INSTALLED -> {
                    MFXButton uninstall = primaryAction( LocalizationManager.get( "library.action.uninstall" ), "dangerZone", () -> uninstallInstalledModpack( entry ) );
                    MFXButton edit = secondaryAction( LocalizationManager.get( "library.action.edit" ), () -> openModpackEditor( entry.pack ) );
                    out.add( uninstall );
                    out.add( edit );
                }
                case MODPACK_AVAILABLE -> {
                    MFXButton install = primaryAction( LocalizationManager.get( "library.action.install" ), "primary", () -> installAvailableModpack( entry ) );
                    out.add( install );
                }
                case VANILLA_INSTALLED -> {
                    MFXButton uninstall = primaryAction( LocalizationManager.get( "library.action.uninstall" ), "dangerZone", () -> uninstallInstalledVanilla( entry ) );
                    out.add( uninstall );
                }
                case VANILLA_AVAILABLE -> {
                    MFXButton install = primaryAction( LocalizationManager.get( "library.action.install" ), "primary", () -> installAvailableVanilla( entry ) );
                    out.add( install );
                }
                case LOADER_AVAILABLE -> {
                    MFXButton install = primaryAction( LocalizationManager.get( "library.action.install" ), "primary", () -> installAvailableLoader( entry ) );
                    out.add( install );
                }
            }
            return out;
        }

        /**
         * Builds a primary action button for a library card.
         *
         * @param label      the button text
         * @param styleClass an extra CSS style class
         * @param onClick    the click handler
         *
         * @return the configured button
         */
        private MFXButton primaryAction( String label, String styleClass, Runnable onClick )
        {
            MFXButton btn = new MFXButton( label );
            btn.getStyleClass().add( styleClass );
            btn.setPrefHeight( 32 );
            btn.setMaxWidth( Double.MAX_VALUE );
            HBox.setHgrow( btn, Priority.ALWAYS );
            btn.setOnAction( e -> onClick.run() );
            return btn;
        }

        /**
         * Builds a secondary action button for a library card.
         *
         * @param label   the button text
         * @param onClick the click handler
         *
         * @return the configured button
         */
        private MFXButton secondaryAction( String label, Runnable onClick )
        {
            MFXButton btn = new MFXButton( label );
            btn.getStyleClass().add( "heroCardSecondaryBtn" );
            btn.setPrefHeight( 32 );
            btn.setMinWidth( javafx.scene.layout.Region.USE_PREF_SIZE );
            btn.setOnAction( e -> onClick.run() );
            return btn;
        }

        /**
         * Builds a stat chip with the base style.
         *
         * @param text the chip text
         *
         * @return the chip label
         */
        private Label buildChip( String text )
        {
            Label chip = new Label( text );
            chip.getStyleClass().add( "stat-chip" );
            return chip;
        }

        /**
         * Builds a stat chip with an additional style class.
         *
         * @param text       the chip text
         * @param extraClass an extra CSS style class
         *
         * @return the chip label
         */
        private Label buildChip( String text, String extraClass )
        {
            Label chip = new Label( text );
            chip.getStyleClass().add( "stat-chip" );
            if ( extraClass != null ) chip.getStyleClass().add( extraClass );
            return chip;
        }
    }

    // =========================================================================================
    //  Action handlers
    // =========================================================================================

    private void uninstallInstalledModpack( LibraryEntry entry )
    {
        if ( entry.pack == null ) return;
        confirmAndUninstallModpack( entry.pack, entry.displayName, stage,
                                    this::showBackgroundStatus,
                                    this::hideBackgroundStatus,
                                    this::rebuildCards );
    }

    /**
     * Reusable uninstall flow: confirmation dialog → background worker that
     * optionally deletes the install folder and removes the pack from the
     * installed list. Used by the Library cards' Uninstall button and the
     * right-click context menus on both the Library cards and the main menu's
     * pack carousel — same prompt, same options, same cleanup, just different
     * progress affordances per caller.
     *
     * @param pack          the installed modpack to remove (no-op when null)
     * @param displayName   user-facing name; appears in the dialog title +
     *                      progress text
     * @param owner         dialog owner Stage (focus / theming)
     * @param showProgress  optional status updater (e.g. bottom-bar label
     *                      flip). Receives the localized progress string;
     *                      ignored when null
     * @param hideProgress  optional callback to dismiss the progress UI
     *                      after the worker finishes (success or failure);
     *                      runs on the FX thread; ignored when null
     * @param onComplete    optional FX-thread callback fired after the
     *                      uninstall succeeds, before progress is hidden;
     *                      typical use is rebuilding the caller's pack
     *                      grid so the removed pack disappears
     */
    public static void confirmAndUninstallModpack( GameModPack pack,
                                                    String displayName,
                                                    Stage owner,
                                                    java.util.function.Consumer< String > showProgress,
                                                    Runnable hideProgress,
                                                    Runnable onComplete )
    {
        if ( pack == null ) return;
        // A launching or running pack can't be uninstalled; say so before asking anything.
        // GameModPackManager.uninstallModPack re-checks, since the game may start while the
        // dialog is open.
        if ( com.micatechnologies.minecraft.launcher.game.session.GameSessionRegistry.get().isPackActive( pack ) ) {
            NotificationManager.warn( LocalizationManager.get( "notification.pack.running.title" ),
                                      LocalizationManager.format( "notification.pack.running.uninstall",
                                                                  displayName ) );
            return;
        }
        int response = GUIUtilities.showQuestionMessage(
                LocalizationManager.get( "dialog.uninstall.modpack.title" ),
                LocalizationManager.format( "dialog.uninstall.modpack.header", displayName ),
                LocalizationManager.get( "dialog.uninstall.modpack.body" ),
                LocalizationManager.get( "dialog.uninstall.button.deleteFiles" ),
                LocalizationManager.get( "dialog.uninstall.button.keepFiles" ),
                owner );
        if ( response == 0 ) return;
        boolean deleteFiles = ( response == 1 );

        if ( showProgress != null ) showProgress.accept(
                LocalizationManager.format( "library.status.removing", displayName ) );
        SystemUtilities.spawnNewTask( () -> {
            try {
                // The manager refuses a running pack before deleting anything, then deletes
                // the folder (when asked) and removes the pack from the list.
                boolean removed = GameModPackManager.uninstallModPack( pack, deleteFiles );
                if ( removed && onComplete != null ) GUIUtilities.JFXPlatformRun( onComplete );
                // A Steam library entry for the pack would now only open the launcher: offer to
                // remove it too. Asks only when a library actually has one.
                if ( removed ) SteamEntryFlow.offerRemovalAfterUninstall( pack.getPackName(), owner );
            }
            finally {
                if ( hideProgress != null ) GUIUtilities.JFXPlatformRun( hideProgress );
            }
        } );
    }

    /**
     * Installs the available modpack backing the given library entry.
     *
     * @param entry the available-modpack entry
     */
    private void installAvailableModpack( LibraryEntry entry )
    {
        if ( entry.pack == null ) return;
        // installModPackByFriendlyName matches the public manifest's friendly-name list, so
        // the available pack's getFriendlyName() is the right key.
        final String friendly = entry.pack.getFriendlyName();
        if ( friendly == null || friendly.isBlank() ) return;
        final String displayName = entry.displayName;
        showBackgroundStatus( LocalizationManager.format( "library.status.installing", displayName ) );
        com.micatechnologies.minecraft.launcher.utilities.FxAsyncTask.runWithFinally( () -> {
            GameModPackManager.installModPackByFriendlyName( friendly );
            GUIUtilities.JFXPlatformRun( this::rebuildCards );
            NotificationManager.success(
                    LocalizationManager.get( "notification.install.modpackSuccess.title" ),
                    LocalizationManager.format( "notification.install.modpackSuccess.body", displayName ) );
        }, this::hideBackgroundStatus );
    }

    /**
     * Uninstalls the installed vanilla version backing the given entry.
     *
     * @param entry the installed-vanilla entry
     */
    private void uninstallInstalledVanilla( LibraryEntry entry )
    {
        if ( entry.vanillaVersionId == null ) return;
        String id = entry.vanillaVersionId;
        int response = GUIUtilities.showQuestionMessage(
                LocalizationManager.get( "dialog.uninstall.vanilla.title" ),
                LocalizationManager.format( "dialog.uninstall.vanilla.header", id ),
                LocalizationManager.get( "dialog.uninstall.modpack.body" ),
                LocalizationManager.get( "dialog.uninstall.button.deleteFiles" ),
                LocalizationManager.get( "dialog.uninstall.button.keepFiles" ),
                stage );
        if ( response == 0 ) return;

        showBackgroundStatus( LocalizationManager.format( "library.status.removingMc", id ) );
        com.micatechnologies.minecraft.launcher.utilities.FxAsyncTask.runWithFinally( () -> {
            if ( response == 1 ) {
                GameModPack vanilla = GameModPack.createVanillaModPack( id );
                try {
                    File installDir = new File( vanilla.getPackRootFolder() );
                    if ( installDir.exists() ) {
                        org.codehaus.plexus.util.FileUtils.deleteDirectory( installDir );
                    }
                }
                catch ( Exception e ) {
                    Logger.logWarningSilent( LocalizationManager.format( "log.gameLibrary.deleteFolderFailed", e.getMessage() ) );
                }
            }
            VanillaVersionManager.uninstallVersion( id );
            GUIUtilities.JFXPlatformRun( this::rebuildCards );
        }, this::hideBackgroundStatus );
    }

    /**
     * Installs the available vanilla version backing the given entry.
     *
     * @param entry the available-vanilla entry
     */
    private void installAvailableVanilla( LibraryEntry entry )
    {
        if ( entry.vanillaVersionId == null ) return;
        String id = entry.vanillaVersionId;
        showBackgroundStatus( LocalizationManager.format( "library.status.installingMc", id ) );
        com.micatechnologies.minecraft.launcher.utilities.FxAsyncTask.runWithFinally( () -> {
            if ( VanillaVersionManager.isInstalled( id ) ) {
                return;
            }
            VanillaVersionManager.installVersion( id );
            GUIUtilities.JFXPlatformRun( this::rebuildCards );
            NotificationManager.success(
                    LocalizationManager.get( "notification.install.vanillaSuccess.title" ),
                    LocalizationManager.format( "notification.install.vanillaSuccess.body", id ) );
        }, this::hideBackgroundStatus );
    }

    /** Install handler for a {@link LibraryEntry.Kind#LOADER_AVAILABLE}
     *  entry. Writes the synthetic loader manifest via
     *  {@link com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager}
     *  and rebuilds cards so the new pack shows up under
     *  Installed Modpacks immediately. */
    private void installAvailableLoader( LibraryEntry entry )
    {
        var v = entry.loaderVersion;
        if ( v == null ) return;
        String label = v.displayName();
        showBackgroundStatus( LocalizationManager.format( "library.status.installingLabel", label ) );
        // Keeps explicit catch(IOException) form here because the
        // failure path surfaces a NotificationManager.error to the
        // user with the loader-specific failed-install body; the
        // generic FxAsyncTask error path would only log.
        SystemUtilities.spawnNewTask( () -> {
            try {
                if ( com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.isInstalled( v ) ) {
                    return;
                }
                com.micatechnologies.minecraft.launcher.game.modpack.LoaderVersionManager.installVersion( v );
                GUIUtilities.JFXPlatformRun( this::rebuildCards );
                NotificationManager.success(
                        LocalizationManager.get( "notification.install.loaderSuccess.title" ),
                        LocalizationManager.format( "notification.install.loaderSuccess.body", label ) );
            }
            catch ( IOException ex ) {
                Logger.logError( LocalizationManager.format( "log.gameLibrary.loaderInstallFailed", label ) );
                Logger.logThrowable( ex );
                NotificationManager.error(
                        LocalizationManager.get( "notification.install.failed.title" ),
                        LocalizationManager.format( "notification.install.failed.body", label, ex.getMessage() ) );
            }
            finally {
                hideBackgroundStatus();
            }
        } );
    }

    /**
     * Opens the modpack editor, optionally pre-loaded with the given pack.
     *
     * @param initialPack the pack to pre-load, or {@code null} for a blank editor
     */
    private void openModpackEditor( GameModPack initialPack )
    {
        SystemUtilities.spawnNewTask( () -> {
            try { MCLauncherGuiController.goToModPackEditorGui( initialPack ); }
            catch ( IOException ex ) {
                Logger.logError( LocalizationManager.get( "log.gameLibrary.openEditorFailed" ) );
                Logger.logThrowable( ex );
            }
        } );
    }

    // =========================================================================================
    //  Background + logo resolution for cards
    // =========================================================================================

    private static void applyEntryBackground( Region bgLayer, LibraryEntry entry )
    {
        // Installed modpacks use the full dynamic-background pipeline (samples logo for a
        // two-color gradient). The dominant-color cache in MCLauncherMainGui keeps subsequent
        // visits fast.
        if ( entry.kind == LibraryEntry.Kind.MODPACK_INSTALLED && entry.pack != null ) {
            MCLauncherMainGui.applyDynamicBackground( bgLayer, entry.pack, resolveLogoForEntry( entry ) );
            return;
        }
        if ( entry.kind == LibraryEntry.Kind.VANILLA_INSTALLED && entry.vanillaVersionId != null ) {
            GameModPack synthetic = GameModPack.createVanillaModPack( entry.vanillaVersionId );
            MCLauncherMainGui.applyDynamicBackground( bgLayer, synthetic, resolveLogoForEntry( entry ) );
            return;
        }
        // Available modpacks — also run through the dynamic-background pipeline so cards
        // visually match their installed siblings. The cache means we only pay the histogram
        // cost on the first card visit per pack; the prefetcher in MCLauncherGuiController
        // populates the cache at app startup so by the time the user opens the library most
        // packs hit it instantly.
        if ( entry.kind == LibraryEntry.Kind.MODPACK_AVAILABLE && entry.pack != null ) {
            MCLauncherMainGui.applyDynamicBackground( bgLayer, entry.pack, resolveLogoForEntry( entry ) );
            return;
        }
        // Available vanilla versions — share the static vanilla CSS class with installed
        // vanilla; no logo means nothing to sample anyway.
        if ( entry.kind == LibraryEntry.Kind.VANILLA_AVAILABLE ) {
            bgLayer.getStyleClass().add( "heroBackgroundDefaultVanilla" );
            return;
        }
        // Available loader versions (Forge/NeoForge/Fabric) — these install
        // as empty packs, so they share the modded-defaults look with the
        // catch-all branch below. Explicit case for exhaustive readability.
        if ( entry.kind == LibraryEntry.Kind.LOADER_AVAILABLE ) {
            bgLayer.getStyleClass().add( "heroBackgroundDefaultForge" );
            return;
        }
        bgLayer.getStyleClass().add( "heroBackgroundDefaultForge" );
    }

    /** No-callback overload for callers that don't care about the
     *  official-logo async upgrade (e.g. dominant-colour sampling for the
     *  card background — the placeholder's brand colour is fine there). */
    private static Image resolveLogoForEntry( LibraryEntry entry )
    {
        return resolveLogoForEntry( entry, img -> { /* no async upgrade needed */ } );
    }

    /** Resolves the logo for a card entry. Critical perf note: for available modpacks we use
     *  {@code pack.getPackLogoURL()} (the source URL from the manifest) directly with
     *  {@code new Image(url, true)} rather than {@code getPackLogoFilepath()} — the latter
     *  triggers an environment cache download synchronously, which on a fresh launcher with
     *  dozens of available packs would block the FX thread for seconds. JavaFX Image with
     *  {@code backgroundLoading=true} fetches the URL on its own worker thread.
     *
     *  <p>For {@code LOADER_AVAILABLE} entries the call returns the canvas placeholder
     *  immediately and (if the official project logo isn't cached on disk yet) fires
     *  {@code onOfficialReady} from the FX thread once the download finishes. The caller
     *  is responsible for guarding against rebind-during-async by checking that the card
     *  still represents the entry whose logo was requested before applying the late
     *  upgrade.</p> */
    private static Image resolveLogoForEntry( LibraryEntry entry,
                                               PlaceholderLogoFactory.ImageReadyCallback onOfficialReady )
    {
        try {
            if ( entry.kind == LibraryEntry.Kind.MODPACK_INSTALLED && entry.pack != null ) {
                Image disk = ModpackImageResolver.resolveLogoFromDisk( entry.pack );
                if ( disk != null ) return disk;
            }
            if ( entry.kind == LibraryEntry.Kind.MODPACK_AVAILABLE && entry.pack != null ) {
                String url = entry.pack.getPackLogoURL();
                if ( url != null && !url.isBlank() ) {
                    return ModpackImageResolver.loadPackLogo( url );
                }
            }
            if ( entry.kind == LibraryEntry.Kind.VANILLA_INSTALLED
                    || entry.kind == LibraryEntry.Kind.VANILLA_AVAILABLE ) {
                // Vanilla cards have no per-version artwork. Use the green-grass
                // "MC" placeholder so the card visually reads as Minecraft at
                // a glance instead of generic launcher branding.
                return PlaceholderLogoFactory.getVanillaLogo();
            }
            if ( entry.kind == LibraryEntry.Kind.LOADER_AVAILABLE
                    && entry.loaderVersion != null ) {
                // Forge / NeoForge / Fabric — return the project's official
                // logo if it's been cached locally, otherwise a brand-coloured
                // placeholder and a background fetch that will upgrade the
                // card once the official PNG lands on disk.
                return PlaceholderLogoFactory.resolveLogo(
                        entry.loaderVersion.loaderType(), onOfficialReady );
            }
        }
        catch ( Exception ignored ) { /* fall through */ }
        return null;
    }
}
