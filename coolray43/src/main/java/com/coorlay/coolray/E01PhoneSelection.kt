package com.coorlay.coolray

internal fun selectAutomaticWirelessPhone(
    phones: List<PairedPhone>,
    connected: Set<String>,
    preferredAddress: String?,
    chosenAddress: String?,
): PairedPhone? {
    val byAddress = phones.associateBy { it.address.uppercase() }
    fun by(address: String?): PairedPhone? = address
        ?.uppercase()
        ?.let(byAddress::get)
    fun isIphone(phone: PairedPhone) = phone.label.contains("iphone", ignoreCase = true)

    val connectedIphones = phones.filter {
        it.address.uppercase() in connected.map(String::uppercase) && isIphone(it)
    }
    if (connectedIphones.size == 1) return connectedIphones.single()
    if (connectedIphones.isEmpty()) return null
    by(chosenAddress)
        ?.takeIf { isIphone(it) && it in connectedIphones }
        ?.let { return it }
    return by(preferredAddress)?.takeIf { isIphone(it) && it in connectedIphones }
}

internal fun selectConnectedFactoryPhone(
    snapshot: BluetoothSnapshot,
    preferredAddress: String?,
    chosenAddress: String?,
): PairedPhone? {
    val hfp = snapshot.phones.firstOrNull {
        it.address in snapshot.hfpConnected && it.address in snapshot.connected
    }
    return hfp ?: selectAutomaticWirelessPhone(
        snapshot.phones.filter { it.label.contains("iphone", ignoreCase = true) },
        snapshot.connected,
        preferredAddress,
        chosenAddress,
    )
}
