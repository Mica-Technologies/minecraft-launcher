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
import com.micatechnologies.minecraft.launcher.utilities.AnnouncementManager;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.RowConstraints;
import javafx.scene.layout.VBox;
import javafx.scene.shape.SVGPath;

import java.util.concurrent.CompletableFuture;
import java.util.function.DoubleUnaryOperator;

/**
 * The end-of-life banner: a warning card with the notice from {@link AnnouncementManager#getEndOfLife()} and,
 * when the notice has a link, a button that opens it in the system browser. It sits at the top of a screen's
 * banner stack, above the ordinary announcement, and has no dismiss button.
 *
 * <p>The card's text wraps, so its height depends on the stack's width. The banner row keeps explicit
 * min/pref/max heights, like the ordinary banner: {@link #sizeRow} sets them to the card's height at the
 * current width plus the announcement's height, and does so again whenever the stack's width changes.</p>
 *
 * @since 2026.12
 */
final class EndOfLifeBanner
{
    /** Smallest height of the card, so a one-line notice is a little taller than the 40 px banner. */
    static final double MIN_HEIGHT = 48;

    /** Key under which a stack's banner is kept in its properties, so a second attach reuses it. */
    private static final String STACK_PROPERTY = EndOfLifeBanner.class.getName();

    private final VBox stack;

    private final HBox root = new HBox( 12 );

    private final Label message = new Label();

    private final Button link = new Button();

    /** The URL the button opens, or {@code null} when the button is hidden. */
    private String url;

    /** The row last sized by {@link #sizeRow}, re-sized when the width changes; {@code null} before. */
    private RowConstraints row;

    /** Height of the ordinary announcement for a given width, as last passed to {@link #sizeRow}. */
    private DoubleUnaryOperator announcementHeight = width -> 0;

    private EndOfLifeBanner( VBox stack )
    {
        this.stack = stack;
        root.getStyleClass().add( "banner-end-of-life" );
        root.setAlignment( Pos.CENTER );
        root.setPadding( new Insets( 10, 28, 10, 28 ) );
        root.setMinHeight( MIN_HEIGHT );
        root.setMaxWidth( Double.MAX_VALUE );

        SVGPath icon = new SVGPath();
        icon.setContent( LauncherIcons.WARNING );
        icon.getStyleClass().add( "eolBannerIcon" );
        message.setGraphic( icon );
        message.getStyleClass().add( "eolBannerText" );
        message.setWrapText( true );
        message.setMaxWidth( Double.MAX_VALUE );
        message.setMinHeight( Region.USE_PREF_SIZE );
        HBox.setHgrow( message, Priority.ALWAYS );

        SVGPath linkIcon = new SVGPath();
        linkIcon.setContent( LauncherIcons.OPEN_EXTERNAL );
        linkIcon.getStyleClass().add( "eolBannerBtnGlyph" );
        link.setGraphic( linkIcon );
        link.getStyleClass().add( "eolBannerBtn" );
        link.setCursor( Cursor.HAND );
        link.setMinWidth( Region.USE_PREF_SIZE );
        link.setOnAction( e -> {
            if ( url != null ) {
                GUIUtilities.openExternalUrl( url );
            }
        } );

        root.getChildren().addAll( message, link );
        root.setVisible( false );
        root.setManaged( false );

        stack.widthProperty().addListener( ( obs, was, now ) -> applyRowSize() );
    }

    /**
     * Puts a banner at the top of {@code stack} (or returns the one already there), then shows the current
     * notice, if any.
     *
     * @param stack the screen's banner stack (the box in the announcement row)
     *
     * @return the banner, or {@code null} when {@code stack} is {@code null}
     */
    static EndOfLifeBanner attach( VBox stack )
    {
        if ( stack == null ) {
            return null;
        }
        Object existing = stack.getProperties().get( STACK_PROPERTY );
        if ( existing instanceof EndOfLifeBanner banner ) {
            banner.refresh();
            return banner;
        }
        EndOfLifeBanner banner = new EndOfLifeBanner( stack );
        stack.getProperties().put( STACK_PROPERTY, banner );
        stack.getChildren().add( 0, banner.root );
        banner.refresh();
        return banner;
    }

    /**
     * Shows the current end-of-life notice, or hides the card when there is none. Safe to call again at any
     * time on the JavaFX thread. Call {@link #sizeRow} afterwards to fit the row.
     *
     * @return whether the card is showing
     */
    boolean refresh()
    {
        AnnouncementManager.EndOfLife notice = AnnouncementManager.getEndOfLife();
        boolean shown = notice != null;
        root.setVisible( shown );
        root.setManaged( shown );
        if ( !shown ) {
            url = null;
            message.setText( "" );
            return false;
        }
        message.setText( notice.getMessage() );
        url = notice.getUrl();
        boolean hasLink = url != null;
        link.setVisible( hasLink );
        link.setManaged( hasLink );
        String label = notice.getLinkLabel();
        link.setText( label != null ? label : LocalizationManager.get( "banner.endOfLife.learnMore" ) );
        return true;
    }

    /**
     * Sizes the banner row to the card (when it shows) plus the ordinary announcement, and keeps it sized
     * as the width changes.
     *
     * @param banner             the screen's banner, or {@code null} (the row then holds only the announcement)
     * @param row                the grid row holding the banner stack
     * @param announcementHeight the ordinary announcement's height for a given width ({@code 0} when hidden)
     */
    static void sizeRow( EndOfLifeBanner banner, RowConstraints row, DoubleUnaryOperator announcementHeight )
    {
        if ( banner == null ) {
            setRowHeight( row, announcementHeight.applyAsDouble( -1 ) );
            return;
        }
        banner.row = row;
        banner.announcementHeight = announcementHeight;
        banner.applyRowSize();
    }

    /** Re-applies the row height from the current width, card and announcement height. */
    private void applyRowSize()
    {
        if ( row == null ) {
            return;
        }
        double width = stack.getWidth() > 0 ? stack.getWidth() : -1;
        double height = announcementHeight.applyAsDouble( width );
        if ( root.isVisible() ) {
            height += Math.max( MIN_HEIGHT, Math.ceil( root.prefHeight( width ) ) );
        }
        setRowHeight( row, height );
    }

    /** Pins a row to a fixed height ({@code 0} collapses it). */
    private static void setRowHeight( RowConstraints row, double height )
    {
        if ( row == null ) {
            return;
        }
        row.setMinHeight( height );
        row.setPrefHeight( height );
        row.setMaxHeight( height );
    }

    /**
     * Runs {@code onFxThread} on the JavaFX thread once the background announcement check has finished (at once
     * when it already has). Does nothing when no check was started.
     *
     * @param onFxThread what to re-render
     */
    static void whenAnnouncementsChecked( Runnable onFxThread )
    {
        CompletableFuture< Void > future = AnnouncementManager.getCheckFuture();
        if ( future != null ) {
            future.whenComplete( ( v, t ) -> GUIUtilities.JFXPlatformRun( onFxThread ) );
        }
    }
}
