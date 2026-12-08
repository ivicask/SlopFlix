package com.edde746.plezy.webremote

import android.content.Context
import android.util.Base64
import coil3.SingletonImageLoader
import com.edde746.plezy.app.AppSession
import com.edde746.plezy.presentation.settings.SettingCheckOption
import com.edde746.plezy.presentation.settings.SettingChecklistRow
import com.edde746.plezy.presentation.settings.SettingChoiceRow
import com.edde746.plezy.presentation.settings.SettingColorRow
import com.edde746.plezy.presentation.settings.SettingLinkRow
import com.edde746.plezy.presentation.settings.SettingNumberRow
import com.edde746.plezy.presentation.settings.SettingOptionRow
import com.edde746.plezy.presentation.settings.SettingRow
import com.edde746.plezy.presentation.settings.SettingSliderRow
import com.edde746.plezy.presentation.settings.SettingSlotRow
import com.edde746.plezy.presentation.settings.SettingTextRow
import com.edde746.plezy.presentation.settings.SettingToggleRow
import com.edde746.plezy.presentation.settings.SettingsEvent
import com.edde746.plezy.presentation.settings.SettingsPageId
import com.edde746.plezy.presentation.settings.SettingsPageStore
import com.edde746.plezy.presentation.settings.SettingsPageUiState
import com.edde746.plezy.presentation.settings.ThemePickerEvent
import com.edde746.plezy.presentation.settings.ThemePickerPage
import com.edde746.plezy.settings.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The app's settings pages for the web remote: the very page stores the TV's settings screens draw from
 * ([com.edde746.plezy.presentation.settings.SettingsStores]), so the web page shows every row the device's settings
 * show, in the app's language, and a change goes through the same code as a change made with the remote control. A page's
 * state goes out as JSON ([page]); an intent comes back by its row's id ([action]).
 *
 * Every call here is made on the main thread, as the stores ask. Stores are kept per page until the app's session
 * changes (a profile switch), then released.
 */
internal class SettingsBridge(private val context: Context) {
    private class Entry(val rows: SettingsPageStore?, val themes: ThemePickerPage?, val job: Job) {
        val events = ConcurrentLinkedQueue<JSONObject>()
    }

    private val scope: CoroutineScope = MainScope()
    private var session: AppSession? = null
    private val entries = HashMap<String, Entry>()

    /** The page [id] of [app] as JSON, with the events its store raised since the last call. */
    fun page(app: AppSession, id: SettingsPageId, arg: String?): JSONObject {
        val entry = entry(app, id, arg)
        val json = entry.rows?.let { stateJson(it.state.value) } ?: themesJson(checkNotNull(entry.themes))
        json.put("page", id.name)
        arg?.let { json.put("arg", it) }
        val events = JSONArray()
        while (true) events.put(entry.events.poll() ?: break)
        return json.put("events", events)
    }

    /** One intent of the page [id]; returns the store's inline error (a number out of range, a bad pattern), or null. */
    fun action(app: AppSession, id: SettingsPageId, arg: String?, body: JSONObject): String? {
        val entry = entry(app, id, arg)
        val row = body.optString("id")
        entry.themes?.let { themes ->
            themes.choose(ThemeMode.valueOf(row))
            return null
        }
        val store = checkNotNull(entry.rows)
        return when (val type = body.optString("type")) {
            "toggle" -> store.toggle(row, body.getBoolean("value")).let { null }
            "choose" -> store.choose(row, body.getString("value")).let { null }
            "number" -> store.setNumber(row, body.getString("value"))
            "slider" -> store.setSlider(row, body.getDouble("value")).let { null }
            "checklist" -> store.setChecked(row, body.getJSONArray("value").let { array -> List(array.length()) { array.getString(it) } }).let { null }
            "text" -> store.submitText(row, body.getString("value"))
            "resetText" -> store.resetText(row)?.let { store.submitText(row, it) }
            "color" -> store.setColor(row, body.getString("value")).let { null }
            "activate" -> store.activate(row).let { null }
            "confirm" -> store.confirm(row).let { null }
            "remove" -> store.remove(row).let { null }
            "import" -> store.imported(Base64.decode(body.getString("value"), Base64.DEFAULT)).let { null }
            "resumed" -> store.resumed().let { null }
            else -> throw IllegalArgumentException("No such action: $type")
        }
    }

    private fun entry(app: AppSession, id: SettingsPageId, arg: String?): Entry {
        if (session !== app) {
            for (old in entries.values) release(old)
            entries.clear()
            session = app
        }
        return entries.getOrPut("${id.name}|${arg.orEmpty()}") {
            if (id == SettingsPageId.THEME) {
                val themes = app.settings.themePicker()
                lateinit var made: Entry
                made = Entry(null, themes, scope.launch {
                    themes.events.collect { event ->
                        val text = when (event) {
                            ThemePickerEvent.OpenEditor -> "The custom theme editor opens on the TV only: use the Remote tab."
                            ThemePickerEvent.OpenSupporter -> "This theme needs Supporter: open it on the TV."
                        }
                        made.events.add(JSONObject().put("type", "message").put("text", text))
                    }
                })
                made
            } else {
                require(id.rows) { "${id.name} has no rows" }
                val store = app.settings.page(id, arg)
                lateinit var made: Entry
                made = Entry(store, null, scope.launch { store.events.collect { event -> eventJson(store, event)?.let(made.events::add) } })
                made
            }
        }
    }

    private fun release(entry: Entry) {
        entry.job.cancel()
        runCatching { entry.rows?.release() }
        runCatching { entry.themes?.release() }
    }

    private fun eventJson(store: SettingsPageStore, event: SettingsEvent): JSONObject? = when (event) {
        is SettingsEvent.Open -> JSONObject().put("type", "open").put("page", event.page.name).put("arg", event.arg ?: JSONObject.NULL)
            .put("supported", event.page.rows || event.page in WEB_PAGES)
        is SettingsEvent.OpenExternal -> JSONObject().put("type", "external").put("target", event.target.name)
        is SettingsEvent.Confirm -> JSONObject().put("type", "confirm").put("id", event.id).put("title", event.title).put("message", event.message)
            .put("confirmLabel", event.confirmLabel).put("destructive", event.destructive)
        is SettingsEvent.EditText -> JSONObject().put("type", "editText").put("row", rowJson(event.row))
        is SettingsEvent.SaveFile -> {
            store.exported(true)
            JSONObject().put("type", "saveFile").put("fileName", event.fileName).put("base64", Base64.encodeToString(event.bytes, Base64.NO_WRAP))
        }
        SettingsEvent.OpenFile -> JSONObject().put("type", "openFile")
        // A font file: the phone picks it and sends its bytes, as it does a settings file.
        SettingsEvent.OpenFontFile -> JSONObject().put("type", "openFile")
        is SettingsEvent.Message -> JSONObject().put("type", "message").put("text", event.text).put("error", event.error)
        is SettingsEvent.OpenUrl -> JSONObject().put("type", "url").put("url", event.url)
        is SettingsEvent.UpdateAvailable -> JSONObject().put("type", "message").put("text", "Update available: ${event.version}")
        SettingsEvent.NativeUpdateCheck -> null
        SettingsEvent.ClearImageCache -> {
            val loader = SingletonImageLoader.get(context)
            loader.memoryCache?.clear()
            scope.launch(Dispatchers.IO) { loader.diskCache?.clear() }
            null
        }
        is SettingsEvent.LogsUploaded -> JSONObject().put("type", "message").put("text", "Logs uploaded. Log ID: ${event.id}")
    }

    private fun stateJson(state: SettingsPageUiState): JSONObject {
        val groups = JSONArray()
        for (group in state.groups) {
            val rows = JSONArray()
            for (row in group.rows) rowJson(row)?.let(rows::put)
            if (rows.length() == 0) continue
            groups.put(JSONObject().put("id", group.id).put("header", group.header ?: JSONObject.NULL).put("footer", group.footer ?: JSONObject.NULL).put("rows", rows))
        }
        val json = JSONObject().put("title", state.title).put("loading", state.loading).put("groups", groups)
        state.header?.let { json.put("header", it) }
        state.empty?.let { json.put("empty", JSONObject().put("title", it.title).put("body", it.body ?: JSONObject.NULL).put("retry", it.retryLabel ?: JSONObject.NULL)) }
        return json
    }

    private fun themesJson(themes: ThemePickerPage): JSONObject {
        val groups = JSONArray()
        for (group in themes.state.value.groups) {
            val rows = JSONArray()
            for (row in group.rows) {
                rows.put(
                    JSONObject().put("type", "link").put("id", row.mode.name).put("title", row.label)
                        .put("subtitle", row.note ?: JSONObject.NULL).put("value", if (row.selected) "✓" else (row.value ?: JSONObject.NULL))
                        .put("enabled", true).put("selected", row.selected),
                )
            }
            groups.put(JSONObject().put("id", group.id).put("header", group.header ?: JSONObject.NULL).put("rows", rows))
        }
        return JSONObject().put("title", "Theme").put("loading", false).put("groups", groups)
    }

    private fun rowJson(row: SettingRow): JSONObject? {
        val json = JSONObject().put("id", row.id).put("title", row.title)
        when (row) {
            is SettingToggleRow -> json.put("type", "toggle").put("subtitle", row.subtitle ?: JSONObject.NULL).put("checked", row.checked).put("enabled", row.enabled)
            is SettingChoiceRow -> {
                val options = JSONArray()
                for (option in row.options) {
                    options.put(JSONObject().put("id", option.id).put("label", option.label).put("selected", option.selected).put("subtitle", option.subtitle ?: JSONObject.NULL))
                }
                json.put("type", "choice").put("subtitle", row.caption ?: JSONObject.NULL).put("value", row.valueLabel).put("options", options).put("enabled", row.enabled)
            }
            is SettingNumberRow -> json.put("type", "number").put("value", row.valueLabel).put("number", row.value).put("min", row.min).put("max", row.max)
                .put("suffix", row.suffix).put("hint", row.hint)
            is SettingSliderRow -> json.put("type", "slider").put("number", row.value).put("min", row.min).put("max", row.max).put("steps", row.steps)
                .put("value", row.valueLabel ?: JSONObject.NULL).put("startLabel", row.startLabel ?: JSONObject.NULL).put("endLabel", row.endLabel ?: JSONObject.NULL)
            is SettingLinkRow -> json.put("type", "link").put("subtitle", row.caption ?: JSONObject.NULL).put("value", row.valueLabel ?: JSONObject.NULL)
                .put("enabled", row.enabled && !row.busy).put("busy", row.busy).put("destructive", row.destructive)
            is SettingChecklistRow -> json.put("type", "checklist").put("subtitle", row.caption ?: JSONObject.NULL).put("value", row.valueLabel).put("options", checkOptions(row.options))
            is SettingTextRow -> json.put("type", "text").put("subtitle", row.caption ?: JSONObject.NULL).put("value", row.value).put("fieldLabel", row.fieldLabel)
                .put("hint", row.hint).put("resetLabel", row.resetLabel ?: JSONObject.NULL).put("monospace", row.monospace)
            is SettingColorRow -> json.put("type", "color").put("value", row.hex)
            // One value of a setting listed as rows (a subtitle font): a tap picks it; an imported one can be removed.
            is SettingOptionRow -> json.put("type", "link").put("subtitle", row.subtitle ?: JSONObject.NULL).put("value", if (row.selected) "✓" else JSONObject.NULL)
                .put("enabled", true).put("selected", row.selected).put("removeLabel", row.removeLabel ?: JSONObject.NULL)
            // A slot is another part of the app's own tile (the Supporter tile, the download folder): the TV draws it.
            is SettingSlotRow -> return null
        }
        return json
    }

    private fun checkOptions(options: List<SettingCheckOption>): JSONArray {
        val array = JSONArray()
        for (option in options) {
            array.put(JSONObject().put("id", option.id).put("label", option.label).put("checked", option.checked).put("locked", option.locked).put("subtitle", option.subtitle ?: JSONObject.NULL))
        }
        return array
    }

    companion object {
        /** The pages without rows the web remote shows its own way: the theme list and the logs. */
        val WEB_PAGES = setOf(SettingsPageId.THEME, SettingsPageId.LOGS)
    }
}
