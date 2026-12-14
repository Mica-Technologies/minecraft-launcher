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

import com.micatechnologies.minecraft.launcher.consts.localization.LocalizationManager;
import com.micatechnologies.minecraft.launcher.game.modpack.import_.ModrinthIndex;
import com.micatechnologies.minecraft.launcher.game.modpack.import_.MrpackImporter;
import io.github.palexdev.materialfx.controls.MFXButton;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

import java.util.Locale;

/**
 * Step-2 confirmation dialog for the modpack-import flow. The user has already
 * seen the project-level preview (name, summary, MC version, mod loader);
 * this dialog shows the actual mod list pulled from the {@code .mrpack}'s
 * {@code modrinth.index.json}, surfaces a few totals (mod count, total
 * download size), and asks for one final Import / Cancel before the
 * launcher commits to writing the manifest and installing.
 *
 * <p>The mod list lives in a scrollable VBox so packs with 100+ mods don't
 * overflow the screen. Each row shows the mod's filename and human-readable
 * size; the rendering is intentionally cheap (Label per row, no fancy
 * styling) because we may be drawing 200+ rows.</p>
 *
 * @since 2026.3
 */
public final class MCLauncherImportConfirmDialog
{
    /**
     * Private constructor — this is a static-only utility class with no instance state and must not be
     * instantiated.
     *
     * @since 2026.3
     */
    private MCLauncherImportConfirmDialog() { /* static-only */ }

    /**
     * Modal-blocks the current FX thread on a new top-level Stage owned by
     * {@code owner}. Returns {@code true} when the user clicked Import,
     * {@code false} on Cancel / window close. Must be called from the FX
     * thread; the caller is expected to have just produced the mrpack
     * download URL + parsed index on a worker thread.
     *
     * @param owner       the owner stage the modal dialog is parented to; may be {@code null} for an
     *                    un-owned dialog
     * @param packName    the modpack's display name; a localized fallback is shown when {@code null} or
     *                    blank
     * @param packVersion the modpack version string for the subtitle line; omitted when {@code null} or
     *                    blank
     * @param index       the parsed {@code modrinth.index.json} providing the file list, dependency
     *                    versions, and per-file sizes rendered in the dialog
     * @return {@code true} if the user clicked Import; {@code false} on Cancel or window close
     * @since 2026.3
     */
    public static boolean showAndAwait( Stage owner, String packName, String packVersion, ModrinthIndex index )
    {
        Stage stage = new Stage( StageStyle.UTILITY );
        stage.initModality( Modality.WINDOW_MODAL );
        if ( owner != null ) stage.initOwner( owner );
        stage.setTitle( LocalizationManager.get( "dialog.importConfirm.title" ) );
        WindowIcons.apply( stage );

        // ----- Header: pack name + summary line + totals -----
        Label title = new Label( ( packName != null && !packName.isBlank() )
                ? packName
                : LocalizationManager.get( "dialog.importConfirm.fallbackName" ) );
        title.getStyleClass().add( "heading-h2" );

        StringBuilder subBuilder = new StringBuilder();
        if ( packVersion != null && !packVersion.isBlank() ) subBuilder.append( LocalizationManager.format( "importConfirm.meta.version", packVersion ) );
        String mc = ( index.dependencies != null ) ? index.dependencies.get( "minecraft" ) : null;
        if ( mc != null && !mc.isBlank() ) {
            if ( subBuilder.length() > 0 ) subBuilder.append( " · " );
            subBuilder.append( LocalizationManager.format( "importConfirm.meta.minecraft", mc ) );
        }
        String[][] loaders = { { "forge", "importConfirm.meta.forge" },
                               { "neoforge", "importConfirm.meta.neoforge" },
                               { "fabric-loader", "importConfirm.meta.fabric" },
                               { "quilt-loader", "importConfirm.meta.quilt" } };
        for ( String[] loader : loaders ) {
            String v = ( index.dependencies != null ) ? index.dependencies.get( loader[ 0 ] ) : null;
            if ( v != null && !v.isBlank() ) {
                if ( subBuilder.length() > 0 ) subBuilder.append( " · " );
                subBuilder.append( LocalizationManager.format( loader[ 1 ], v ) );
            }
        }
        Label subtitle = new Label( subBuilder.toString() );
        subtitle.getStyleClass().add( "subtle" );

        // Count entries by category. The mod list is the headline; configs /
        // resourcepacks / shaderpacks get summarized as a trailing "+N other
        // files" line so the dialog doesn't overflow with low-signal rows.
        int modCount = 0;
        int configCount = 0;
        int rpCount = 0;
        int spCount = 0;
        int otherCount = 0;
        long totalBytes = 0;
        java.util.Set< String > hosts = new java.util.TreeSet<>();
        if ( index.files != null ) {
            // Classified the way the importer installs them, so every file that lands in mods/
            // is listed below by the name it gets there.
            for ( ModrinthIndex.File f : index.files ) {
                if ( !MrpackImporter.isInstalled( f ) ) continue;
                totalBytes += Math.max( 0L, f.fileSize );
                try {
                    String host = java.net.URI.create( f.downloads.get( 0 ) ).getHost();
                    if ( host != null ) hosts.add( host.toLowerCase( Locale.ROOT ) );
                }
                catch ( IllegalArgumentException ignored ) {
                    hosts.add( "?" );
                }
                switch ( MrpackImporter.targetOf( f.path ) ) {
                    case CONFIG -> configCount++;
                    case RESOURCE_PACKS -> rpCount++;
                    case SHADER_PACKS -> spCount++;
                    default -> modCount++;
                }
            }
        }

        Label totals = new Label( buildTotalsText( modCount, configCount, rpCount, spCount, otherCount, totalBytes ) );
        totals.getStyleClass().add( "type-body-small" );
        Label hostsLabel = new Label( LocalizationManager.format( "importConfirm.hosts", String.join( ", ", hosts ) ) );
        hostsLabel.getStyleClass().add( "type-body-small" );
        hostsLabel.setWrapText( true );
        hostsLabel.setVisible( !hosts.isEmpty() );
        hostsLabel.setManaged( !hosts.isEmpty() );

        // ----- Mod list (scrollable) -----
        VBox modListContent = new VBox( 2 );
        modListContent.setPadding( new Insets( 4, 8, 4, 8 ) );
        boolean anyShown = false;
        if ( index.files != null ) {
            for ( ModrinthIndex.File f : index.files ) {
                if ( !MrpackImporter.isInstalled( f )
                        || MrpackImporter.targetOf( f.path ) != MrpackImporter.Target.MODS ) continue;
                String filename = MrpackImporter.installedName( f.path );
                String size = formatBytes( Math.max( 0L, f.fileSize ) );
                Label row = new Label( ( size == null ? "" : "[" + size + "]  " ) + filename );
                row.getStyleClass().addAll( "type-label-small", "text-mono" );
                modListContent.getChildren().add( row );
                anyShown = true;
            }
        }
        if ( !anyShown ) {
            Label empty = new Label( LocalizationManager.get( "importConfirm.empty" ) );
            empty.getStyleClass().add( "subtle" );
            empty.getStyleClass().add( "type-label-small" );
            modListContent.getChildren().add( empty );
        }

        ScrollPane modListScroll = new ScrollPane( modListContent );
        modListScroll.setFitToWidth( true );
        modListScroll.setPrefHeight( 280 );
        modListScroll.setMaxHeight( 360 );
        modListScroll.setHbarPolicy( ScrollPane.ScrollBarPolicy.NEVER );

        // ----- Footer: Import / Cancel -----
        final boolean[] confirmed = { false };
        MFXButton importBtn = new MFXButton( LocalizationManager.get( "common.button.import" ) );
        importBtn.getStyleClass().add( "primary" );
        importBtn.setOnAction( e -> {
            confirmed[ 0 ] = true;
            stage.close();
        } );
        MFXButton cancelBtn = new MFXButton( LocalizationManager.get( "common.button.cancel" ) );
        cancelBtn.setOnAction( e -> {
            confirmed[ 0 ] = false;
            stage.close();
        } );

        Region spacer = new Region();
        HBox.setHgrow( spacer, Priority.ALWAYS );
        HBox footer = new HBox( 8, spacer, cancelBtn, importBtn );
        footer.setAlignment( Pos.CENTER_RIGHT );
        footer.setPadding( new Insets( 12, 0, 0, 0 ) );

        Label note = new Label( LocalizationManager.get( "importConfirm.note" ) );
        note.setWrapText( true );
        note.getStyleClass().add( "subtle" );
        note.getStyleClass().add( "type-label-small" );

        VBox root = new VBox( 8, title, subtitle, totals, hostsLabel, modListScroll, note, footer );
        root.setPadding( new Insets( 16 ) );
        root.getStyleClass().add( "rootPane" );

        Scene scene = new Scene( UiScale.wrap( root ), 600 * UiScale.get(), 520 * UiScale.get() );
        UiScale.install( scene );
        stage.setScene( scene );

        // Install the active theme on the dialog's own Parent root rather than
        // copy stylesheets off the owner Scene. The launcher attaches theme
        // CSS to the owner's Parent (via MCLauncherGuiWindow), not to its
        // Scene, so inheriting from owner.getScene().getStylesheets() picks
        // up nothing and the dialog renders in JavaFX's stock light gray
        // regardless of the active theme. installCurrentThemeStylesheets
        // also sets a solid root background + scene fill so native-themed
        // dialogs (which use transparent -color-bg for DWM Mica) don't
        // composite to white over the desktop.
        com.micatechnologies.minecraft.launcher.gui.MCLauncherGuiWindow
                .installCurrentThemeStylesheets( scene.getRoot() );

        // Match the OS title-bar appearance (dark vs light chrome) to the
        // active launcher theme. Mirrors the recipe used by the quick-start
        // wizard + GUIUtilities.themeAlertChrome — WindowChromeManager
        // handles per-platform routing (DWM on Windows, NSWindow appearance
        // on macOS, no-op on Linux) and defers via WINDOW_SHOWN if the
        // stage isn't realized yet, so calling pre-showAndWait is safe.
        try {
            boolean lightChrome = GUIUtilities.isLightChrome(
                    com.micatechnologies.minecraft.launcher.config.ConfigManager.getTheme() );
            com.micatechnologies.minecraft.launcher.utilities.WindowChromeManager
                    .applyTitleBarDarkMode( stage, !lightChrome );
        }
        catch ( Throwable ignored ) { /* chrome theming is best-effort */ }

        stage.showAndWait();
        return confirmed[ 0 ];
    }

    // ===== helpers =====

    /**
     * Builds the localized, pluralized totals line shown above the mod list — e.g.
     * "12 mods, 1 config, 2 resource packs  ·  847 MB". Category counts that are zero are omitted
     * entirely, and the trailing size segment is dropped when {@code totalBytes} formats to
     * {@code null} (non-positive).
     *
     * @param mods       number of {@code mods/} entries
     * @param configs    number of {@code config/} entries
     * @param rps        number of {@code resourcepacks/} entries
     * @param sps        number of {@code shaderpacks/} entries
     * @param other      number of entries in none of the above categories
     * @param totalBytes the summed download size of all entries, in bytes
     * @return the assembled, localized totals string
     * @since 2026.3
     */
    private static String buildTotalsText( int mods, int configs, int rps, int sps, int other, long totalBytes )
    {
        // Each count key is a MessageFormat choice pattern, so the plural form is chosen per
        // language in the bundle rather than by an English "== 1" test here. The list separator
        // and the size separator are keys too, since both differ by script (、 / ، / ,).
        String text = LocalizationManager.format( "importConfirm.totals.mods", mods );
        text = appendCount( text, "importConfirm.totals.configs", configs );
        text = appendCount( text, "importConfirm.totals.resourcePacks", rps );
        text = appendCount( text, "importConfirm.totals.shaderPacks", sps );
        text = appendCount( text, "importConfirm.totals.otherFiles", other );
        String size = formatBytes( totalBytes );
        if ( size != null ) {
            text = LocalizationManager.format( "importConfirm.totals.withSize", text,
                                               LocalizationManager.format( "importConfirm.totals.size", size ) );
        }
        return text;
    }

    /**
     * Appends one localized category count to the totals list, or returns the list unchanged
     * when the count is zero.
     *
     * @param list  the totals text so far
     * @param key   the category's choice-pattern key
     * @param count the number of entries in the category
     * @return the list with the count joined on, localized
     * @since 2026.10
     */
    private static String appendCount( String list, String key, int count )
    {
        if ( count <= 0 ) return list;
        return LocalizationManager.format( "importConfirm.totals.join", list, LocalizationManager.format( key, count ) );
    }

    /**
     * Extracts the final path segment (filename) from a mod entry path, tolerating both forward and
     * backslash separators.
     *
     * @param path the entry path (e.g. {@code "mods/jei-1.16.5.jar"}); may be {@code null}
     * @return the filename portion, the whole input if it has no separator, or "" if {@code path} is
     *         {@code null}
     * @since 2026.3
     */
    private static String fileBasename( String path )
    {
        if ( path == null ) return "";
        String norm = path.replace( '\\', '/' );
        int slash = norm.lastIndexOf( '/' );
        return slash < 0 ? norm : norm.substring( slash + 1 );
    }

    /** Compact byte size formatter — "12.4 MB", "847 KB", "1.2 GB". Returns
     *  {@code null} for non-positive sizes so the caller skips the "[size]"
     *  prefix entirely rather than show "[0 B]".
     *
     * @param bytes the size in bytes to format
     * @return a human-readable size string, or {@code null} if {@code bytes} is non-positive
     * @since 2026.3
     */
    private static String formatBytes( long bytes )
    {
        if ( bytes <= 0 ) return null;
        return com.micatechnologies.minecraft.launcher.utilities.UnitFormatter.bytes( bytes );
    }
}
