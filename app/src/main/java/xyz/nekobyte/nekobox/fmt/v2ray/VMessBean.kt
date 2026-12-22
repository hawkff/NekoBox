package xyz.nekobyte.nekobox.fmt.v2ray

import xyz.nekobyte.nekobox.fmt.KryoConverters

class VMessBean : StandardV2RayBean() {
    @JvmField
    var alterId: Int? = null

    override fun initializeDefaultValues() {
        super.initializeDefaultValues()
        alterId = (if (alterId != null) alterId else 0)
        if (alterId!! == -1) {
            encryption = (if (!encryption.isNullOrBlank()) encryption else "")
        } else {
            if (!(isVLESS)) {
                encryption = (if (!encryption.isNullOrBlank()) encryption else "auto")
            }
        }
    }

    override fun clone(): VMessBean = KryoConverters.deserialize(VMessBean(), KryoConverters.serialize(this))
}
