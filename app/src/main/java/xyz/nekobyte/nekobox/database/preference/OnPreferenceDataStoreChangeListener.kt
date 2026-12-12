package xyz.nekobyte.nekobox.database.preference

interface OnPreferenceDataStoreChangeListener {
    fun onPreferenceDataStoreChanged(store: RoomPreferenceDataStore, key: String)
}
