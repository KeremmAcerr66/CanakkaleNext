package com.canakkale.next.data

import android.content.Context
import com.canakkale.next.model.normalizeTr

/**
 * Kullanıcının favori otobüs hatlarını cihazda kalıcı olarak saklar.
 * Hatlar listesi açıldığında favori hatlar daima en üstte sıralanır.
 */
object FavoriteRoutesStore {

    private const val PREFS_NAME = "favorite_routes_prefs"
    private const val KEY_FAVORITES = "favorite_norm_codes"

    private val lock = Any()
    private var loaded = false
    private val favorites = LinkedHashSet<String>()

    fun ensureLoaded(context: Context) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = prefs.getStringSet(KEY_FAVORITES, emptySet()).orEmpty()
            favorites.clear()
            for (code in saved) {
                val norm = normalizeTr(code)
                if (norm.isNotEmpty()) favorites.add(norm)
            }
        }
    }

    fun isFavorite(context: Context, lineCode: String): Boolean {
        ensureLoaded(context)
        val norm = normalizeTr(lineCode)
        if (norm.isEmpty()) return false
        synchronized(lock) {
            return norm in favorites
        }
    }

    fun toggle(context: Context, lineCode: String): Boolean {
        ensureLoaded(context)
        val norm = normalizeTr(lineCode)
        if (norm.isEmpty()) return false
        val nowFav: Boolean
        val copy: Set<String>
        synchronized(lock) {
            nowFav = if (norm in favorites) {
                favorites.remove(norm)
                false
            } else {
                favorites.add(norm)
                true
            }
            copy = LinkedHashSet(favorites)
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_FAVORITES, copy)
            .apply()
        return nowFav
    }

    fun all(context: Context): Set<String> {
        ensureLoaded(context)
        synchronized(lock) {
            return HashSet(favorites)
        }
    }
}
