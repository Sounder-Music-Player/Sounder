package org.nov0caina.sounder.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.regex.Pattern
import javax.xml.parsers.DocumentBuilderFactory

class LocalizationParityTest {

    private fun loadStringMap(path: String): Map<String, String> {
        val file = File(path)
        assertTrue("Resource file must exist: $path", file.exists())

        val factory = DocumentBuilderFactory.newInstance()
        val builder = factory.newDocumentBuilder()
        val doc = builder.parse(file)
        val stringNodes = doc.getElementsByTagName("string")

        val map = mutableMapOf<String, String>()
        for (i in 0 until stringNodes.length) {
            val node = stringNodes.item(i)
            val name = node.attributes.getNamedItem("name")?.nodeValue
            if (name != null) {
                map[name] = node.textContent.trim()
            }
        }
        return map
    }

    @Test
    fun testResourceBundleParityAcrossEnglishSpanishAndFrench() {
        val baseStrings = loadStringMap("src/main/res/values/strings.xml")
        val esStrings = loadStringMap("src/main/res/values-es/strings.xml")
        val frStrings = loadStringMap("src/main/res/values-fr/strings.xml")
        val deStrings = loadStringMap("src/main/res/values-de/strings.xml")
        val caStrings = loadStringMap("src/main/res/values-ca/strings.xml")

        // 1. Every key in default bundle must be present in Spanish, French, German and Catalan
        val missingInEs = baseStrings.keys - esStrings.keys
        val missingInFr = baseStrings.keys - frStrings.keys
        val missingInDe = baseStrings.keys - deStrings.keys
        val missingInCa = baseStrings.keys - caStrings.keys

        assertTrue("Missing Spanish keys: $missingInEs", missingInEs.isEmpty())
        assertTrue("Missing French keys: $missingInFr", missingInFr.isEmpty())
        assertTrue("Missing German keys: $missingInDe", missingInDe.isEmpty())
        assertTrue("Missing Catalan keys: $missingInCa", missingInCa.isEmpty())

        // 2. Format specifiers must match exactly
        val placeholderPattern = Pattern.compile("%(\\d+\\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[a-zA-Z%]")

        baseStrings.forEach { (key, baseValue) ->
            fun extractTokens(text: String): List<String> {
                val matcher = placeholderPattern.matcher(text)
                val tokens = mutableListOf<String>()
                while (matcher.find()) {
                    tokens.add(matcher.group())
                }
                return tokens.sorted()
            }

            val baseTokens = extractTokens(baseValue)
            val esTokens = extractTokens(esStrings[key] ?: "")
            val frTokens = extractTokens(frStrings[key] ?: "")
            val deTokens = extractTokens(deStrings[key] ?: "")
            val caTokens = extractTokens(caStrings[key] ?: "")

            assertEquals("Placeholder mismatch in Spanish for key '$key'", baseTokens, esTokens)
            assertEquals("Placeholder mismatch in French for key '$key'", baseTokens, frTokens)
            assertEquals("Placeholder mismatch in German for key '$key'", baseTokens, deTokens)
            assertEquals("Placeholder mismatch in Catalan for key '$key'", baseTokens, caTokens)
        }
    }

    @Test
    fun testCoreStreamingTerminologyIsProperlyLocalized() {
        val baseStrings = loadStringMap("src/main/res/values/strings.xml")
        val esStrings = loadStringMap("src/main/res/values-es/strings.xml")
        val frStrings = loadStringMap("src/main/res/values-fr/strings.xml")
        val deStrings = loadStringMap("src/main/res/values-de/strings.xml")
        val caStrings = loadStringMap("src/main/res/values-ca/strings.xml")

        // English defaults
        assertEquals("Home", baseStrings["nav_home"])
        assertEquals("Search", baseStrings["nav_search"])
        assertEquals("Your Library", baseStrings["nav_library"])
        assertEquals("Trending Tracks", baseStrings["header_trending_tracks"])
        assertEquals("Download song", baseStrings["lbl_download_track"])
        assertEquals("Recent Downloads", baseStrings["lbl_recent_downloads"])

        // Spanish localizations
        assertEquals("Inicio", esStrings["nav_home"])
        assertEquals("Buscar", esStrings["nav_search"])
        assertEquals("Tu Biblioteca", esStrings["nav_library"])
        assertEquals("Canciones en Tendencia", esStrings["header_trending_tracks"])
        assertEquals("Descargar canción", esStrings["lbl_download_track"])
        assertEquals("Descargas Recientes", esStrings["lbl_recent_downloads"])

        // French localizations
        assertEquals("Accueil", frStrings["nav_home"])
        assertEquals("Rechercher", frStrings["nav_search"])
        assertEquals("Votre bibliothèque", frStrings["nav_library"])
        assertEquals("Titres populaires", frStrings["header_trending_tracks"])
        assertEquals("Télécharger le titre", frStrings["lbl_download_track"])

        // German localizations
        assertEquals("Start", deStrings["nav_home"])
        assertEquals("Suchen", deStrings["nav_search"])
        assertEquals("Deine Bibliothek", deStrings["nav_library"])
        assertEquals("Beliebte Titel", deStrings["header_trending_tracks"])
        assertEquals("Titel herunterladen", deStrings["lbl_download_track"])

        // Catalan localizations
        assertEquals("Inici", caStrings["nav_home"])
        assertEquals("Cerca", caStrings["nav_search"])
        assertEquals("La teva biblioteca", caStrings["nav_library"])
        assertEquals("Cançons en tendència", caStrings["header_trending_tracks"])
        assertEquals("Baixa la cançó", caStrings["lbl_download_track"])
        assertEquals("Baixades recents", caStrings["lbl_recent_downloads"])

        // Song Details terminology
        assertEquals("View details", baseStrings["lbl_song_detail"])
        assertEquals("Song details", baseStrings["lbl_props"])
        assertEquals("Ver Detalles", esStrings["lbl_song_detail"])
        assertEquals("Detalles de la canción", esStrings["lbl_props"])
        assertEquals("Go to online album", baseStrings["lbl_go_to_online_album"])
        assertEquals("Ir al álbum online", esStrings["lbl_go_to_online_album"])
    }

    @Test
    fun testRecentDownloadsAndLibraryTabsAcrossAll61Locales() {
        val baseStrings = loadStringMap("src/main/res/values/strings.xml")
        val resDir = File("src/main/res")
        val localeDirs = resDir.listFiles { file ->
            file.isDirectory && file.name.startsWith("values-") && File(file, "strings.xml").exists()
        }.orEmpty().sortedBy { it.name }

        assertEquals("Expected 61 language bundles", 61, localeDirs.size)

        val requiredKeys = listOf(
            "lbl_recent_downloads",
            "lng_empty_downloads",
            "download_status_queued",
            "download_retrying",
            "btn_downloading",
            "download_failed",
            "lbl_cancel",
            "lbl_ok",
            "set_lib_tabs",
            "desc_tab_handle",
            "lng_queue_added",
            "lbl_songs",
            "lbl_albums",
            "lbl_artists",
            "lbl_genres",
            "lbl_playlists",
            "lbl_new_playlist",
            "lbl_import_playlist",
            "lbl_edit_playlist",
            "lbl_choose_cover",
            "lbl_remove_cover",
            "set_streaming_cache_size",
            "set_clear_streaming_cache",
            "fmt_streaming_cache_usage",
            "msg_streaming_cache_cleared",
            "lbl_offline_backup",
            "offline_backup_subtitle",
            "offline_backup_storage_summary",
            "offline_backup_mode_badge",
            "btn_play_all",
            "btn_shuffle_play",
            "filter_chip_all",
            "filter_chip_artists",
            "filter_chip_albums",
            "lng_empty_offline_backup",
            "msg_offline_backup_ready",
            "btn_listen",
            "lbl_scan_device",
            "lbl_select_folders",
            "set_detected_folders",
            "lbl_rescan_folders",
            "desc_rescan_folders",
            "lbl_choose_another_folder",
            "lbl_folder_always_included",
            "lbl_custom_folder",
            "lbl_no_music_folders_found",
            "lng_no_music_folders_found",
            "lng_grant_storage_discover",
            "set_filter_settings",
            "set_exclude_short_audio",
            "set_exclude_short_audio_desc",
            "set_exclude_voice_notes",
            "set_exclude_voice_notes_desc",
            "set_exclude_non_music",
            "set_exclude_non_music_desc",
            "set_locations",
            "set_locations_desc",
            "set_scan_device_desc",
            "msg_scanning_device_music",
            "info_app_desc",
            "set_genre_christian",
            "set_genre_christian_desc",
            "genre_christian_worship",
            "set_genre_kpop",
            "set_genre_kpop_desc",
            "lbl_song_detail",
            "lbl_props",
            "btn_view_grid",
            "btn_view_carousel",
            "btn_show_more",
            "btn_show_less",
            "lbl_go_to_online_album",
            "set_privacy_insights_category",
            "set_local_listening_insights",
            "set_local_listening_insights_desc",
            "set_clear_listening_history",
            "set_clear_listening_history_desc",
            "msg_confirm_clear_listening_history",
            "msg_listening_history_cleared",
            "fmt_because_you_listen_to",
            "header_because_you_listen_sub",
            "fmt_monthly_listening_hours",
            "fmt_monthly_listening_minutes",
            "msg_download_deleted",
            "dialog_download_cellular_title",
            "dialog_download_cellular_message",
            "btn_download_now",
            "btn_wait_for_wifi",
            "msg_download_waiting_wifi",
            "dialog_download_waiting_title",
            "dialog_download_waiting_message",
            "lbl_change_artist_photo",
            "lbl_official_artist_photos",
            "lbl_choose_from_gallery",
            "lbl_reset_artist_photo",
            "msg_loading_artist_photos",
            "msg_no_official_artist_photos",
            "msg_artist_photos_offline",
            "msg_artist_photo_updated",
            "msg_artist_photo_reset",
            "err_artist_photo_save_failed",
            "lbl_donate_kofi",
            "set_support_project",
            "set_support_project_desc",
            "support_sheet_title",
            "support_sheet_body",
            "support_hero_title",
            "support_hero_body",
            "support_kofi_btn",
            "support_paypal_btn",
            "support_not_now",
            "desc_dismiss_support_banner",
            "fmt_support_milestone_hours",
            "fmt_support_milestone_downloads",
            "support_milestone_body",
            "btn_back_to_top",
            "desc_clear_search",
            "err_playback_unplayable_queue",
            "lbl_filter_favorites",
            "lbl_filter_downloaded",
            "lbl_save_to_library",
            "lbl_remove_from_library",
            "msg_album_saved_to_library",
            "msg_album_removed_from_library",
            "desc_album_status_downloaded",
            "desc_album_status_partial",
            "desc_album_status_online",
            "lng_empty_albums_filtered",
            "error_no_offline_tracks_in_album",
            "lbl_download_playlist",
            "lbl_download_playlist_remaining",
            "lbl_cancel_playlist_downloads",
            "lbl_delete_playlist_downloads",
            "desc_playlist_downloading_progress",
            "msg_batch_enqueued_for_download",
            "msg_playlist_already_downloaded",
            "msg_playlist_downloads_cancelled",
            "msg_playlist_downloads_deleted",
            "dialog_batch_download_cellular_message",
            "dialog_playlist_downloading_title",
            "dialog_playlist_downloading_message",
            "msg_confirm_delete_playlist_downloads",
            "lbl_download_selected",
            "lbl_download_selected_count",
            "lbl_import_from_platform",
            "lbl_bring_playlists_to_sounder",
            "lbl_provider_youtube_music",
            "lbl_provider_deezer",
            "lbl_provider_apple_music",
            "lbl_provider_spotify",
            "set_migrate_external_playlists",
            "set_migrate_external_playlists_desc",
            "title_external_migration",
            "tab_migration_link",
            "tab_migration_csv_text",
            "hint_migration_url",
            "btn_paste_link",
            "btn_fetch_playlist",
            "btn_choose_csv_file",
            "hint_migration_playlist_name",
            "hint_migration_plain_text",
            "btn_import_tracks",
            "btn_view_last_report",
            "msg_migration_supported_hint",
            "msg_migration_apple_profile_unsupported",
            "msg_migration_unsupported_provider",
            "msg_migration_invalid_link",
            "msg_migration_spotify_cap_hint",
            "msg_migration_apple_partial_hint",
            "msg_migration_no_tracks_found",
            "msg_migration_extracting",
            "msg_migration_preparing",
            "title_profile_playlist_picker",
            "btn_select_all",
            "btn_deselect_all",
            "fmt_import_selected_count",
            "fmt_track_count",
            "notif_migration_channel_name",
            "notif_migration_title",
            "notif_migration_progress",
            "notif_migration_done_title",
            "notif_migration_done_summary",
            "title_migration_report",
            "lbl_migration_imported",
            "lbl_migration_review",
            "lbl_migration_unmatched",
            "lbl_migration_atv_not_found",
            "btn_swap_match",
            "btn_remove_from_report",
            "btn_search_atv",
            "hint_search_atv_track",
            "msg_migration_cancelled",
            "msg_migration_no_atv_results",
            "msg_migration_track_updated",
            "msg_migration_track_removed",
            "msg_migration_track_added",
            "dialog_migration_duplicate_title",
            "dialog_migration_duplicate_message",
            "dialog_migration_duplicate_multi_message",
            "btn_migration_merge_new",
            "btn_migration_replace_existing",
            "btn_migration_create_copy",
            "msg_migration_queued",
            "msg_migration_private_playlist",
            "msg_migration_dynamic_mix",
            "msg_migration_file_too_large",
            "msg_migration_track_limit_hint",
            "lbl_website",
            "lbl_migration_stat_imported",
            "lbl_migration_stat_review",
            "lbl_migration_stat_unmatched",
            "msg_migration_tab_empty",
            "lbl_migration_section_active",
            "fmt_migration_section_active_count",
            "lbl_migration_section_history",
            "msg_migration_history_empty",
            "lbl_migration_status_queued",
            "lbl_migration_status_paused_network",
            "lbl_migration_status_completed",
            "lbl_migration_status_partial",
            "lbl_migration_status_cancelled",
            "lbl_migration_status_failed",
            "lbl_migration_retry",
            "lbl_migration_remove_history",
            "fmt_migration_target_playlist",
            "fmt_provider_with_tracks",
            "fmt_migration_history_summary",
            "fmt_migration_notif_with_queued",
            "fmt_migration_banner_single",
            "fmt_migration_banner_single_queued",
            "fmt_migration_banner_multi",
            "fmt_migration_banner_multi_queued",
            "fmt_migration_banner_queued_only",
            "cd_hide_monthly_banner",
            "cd_open_monthly_insights",
            "msg_monthly_banner_snoozed",
            "monthly_insights_title",
            "monthly_insights_subtitle",
            "monthly_insights_total_label",
            "monthly_insights_active_days_label",
            "fmt_monthly_insights_days",
            "fmt_monthly_insights_delta_up",
            "fmt_monthly_insights_delta_down",
            "monthly_insights_delta_same",
            "monthly_insights_peak_time_label",
            "monthly_insights_time_morning",
            "monthly_insights_time_afternoon",
            "monthly_insights_time_evening",
            "monthly_insights_time_night",
            "monthly_insights_source_label",
            "fmt_monthly_insights_source_split",
            "monthly_insights_top_artists",
            "monthly_insights_top_tracks",
            "fmt_monthly_insights_plays",
            "monthly_insights_empty",
            "btn_hide_banner_7_days",
            "btn_insights_settings",
        )

        val removedLegacyKeys = listOf(
            "lng_file_picker",
            "lng_system_database",
            "lng_grant_storage_anyway",
            "lng_grant_storage_required",
            "lng_include_folders",
            "lng_exclude_folders",
            "set_saf_multithread",
            "set_saf_multithread_desc",
            "set_with_hidden",
            "set_with_hidden_desc",
            "set_load_from",
            "set_file_picker",
            "set_system_database",
            "set_grant_storage_anyway",
            "set_folders_to_load",
            "set_folders_to_ignore",
            "set_filtered_folders",
            "set_filter_mode",
            "set_include",
            "set_exclude",
            "set_extra_settings",
            "set_excluded_locations",
            "set_excluded_locations_desc",
            "lbl_no_folders",
            "desc_add_folder",
            "set_reindex",
            "set_reindex_desc",
            "set_rescan",
            "set_rescan_desc",
        )

        for (legacyKey in removedLegacyKeys) {
            assertFalse("Removed legacy key '$legacyKey' still in values/strings.xml", baseStrings.containsKey(legacyKey))
        }

        val placeholderPattern = Pattern.compile("%(\\d+\\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[a-zA-Z%]")
        fun extractTokens(text: String): List<String> {
            val matcher = placeholderPattern.matcher(text)
            val tokens = mutableListOf<String>()
            while (matcher.find()) {
                tokens.add(matcher.group())
            }
            return tokens.sorted()
        }

        for (dir in localeDirs) {
            val localeStrings = loadStringMap(File(dir, "strings.xml").path)
            for (key in requiredKeys) {
                val value = localeStrings[key]
                assertFalse("Missing or blank key '$key' in ${dir.name}", value.isNullOrBlank())
                assertEquals(
                    "Placeholder mismatch for '$key' in ${dir.name}",
                    extractTokens(baseStrings[key] ?: ""),
                    extractTokens(value ?: ""),
                )
            }
            for (legacyKey in removedLegacyKeys) {
                assertFalse(
                    "Removed legacy key '$legacyKey' still in ${dir.name}",
                    localeStrings.containsKey(legacyKey),
                )
            }
        }
    }
}
