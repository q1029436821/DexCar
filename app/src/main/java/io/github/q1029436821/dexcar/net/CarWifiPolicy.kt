package io.github.q1029436821.dexcar.net

import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.NetworkCapabilities
import android.net.LinkProperties
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import java.net.Inet6Address
import java.net.InetAddress

/** A Wi-Fi capability alone is not proof that an unvalidated AP belongs to this car. */
internal object CarWifiPolicy {
    fun handoffSourceSsid(rawSsid: String?, target: String): String? =
        visibleSsid(rawSsid)?.takeUnless { it == target }

    fun visibleSsid(value: String?): String? =
        value?.takeUnless { it == WifiManager.UNKNOWN_SSID }?.removeSurrounding("\"")?.takeUnless { it.isBlank() }

    fun isStationJoining(state: SupplicantState?): Boolean = when (state) {
        SupplicantState.AUTHENTICATING, SupplicantState.ASSOCIATING, SupplicantState.ASSOCIATED,
        SupplicantState.FOUR_WAY_HANDSHAKE, SupplicantState.GROUP_HANDSHAKE -> true
        else -> false
    }

    fun joiningStationSsid(value: String?, state: SupplicantState?): String? =
        if (isStationJoining(state)) visibleSsid(value) else null

    fun connectedStationSsid(value: String?, state: SupplicantState?): String? =
        if (state == SupplicantState.COMPLETED) visibleSsid(value) else null

    fun hasUsableAddress(link: LinkProperties?): Boolean =
        link?.linkAddresses?.any(::isUsableLinkAddress) == true

    /** DAD 尚未完成（tentative）或已失败的地址不能用来判断车机热点已就绪，也不能拿去 bind。 */
    fun isUsableLinkAddress(linkAddress: LinkAddress): Boolean =
        isUsableLinkAddress(linkAddress.address, linkAddress.flags)

    fun isUsableLinkAddress(address: InetAddress, flags: Int): Boolean =
        isUsableAddress(address) && flags and (IFA_F_TENTATIVE or IFA_F_DADFAILED) == 0

    /** 绑定前还要求系统已经给出可用路由；只有 tentative 链路本地地址时网络仍在 CONNECTING。 */
    fun isReadyForBind(link: LinkProperties?): Boolean =
        link != null && link.routes.isNotEmpty() && link.linkAddresses.any(::isUsableLinkAddress)

    fun isUsableAddress(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress &&
            (address is Inet6Address || !address.isLinkLocalAddress)

    /**
     * 当 VPN 以非旁路方式接管本应用时，Android 会拒绝 bindProcessToNetwork 和 Network.bindSocket
     * （netd 返回 EPERM），DexCar 无法访问车机热点。只有本应用已被排除在 VPN 之外
     * （应用分流/not in VPN Uid range）时 activeNetwork 才不是 VPN，这里才不会命中。
     */
    fun isVpnCapturingAllTraffic(connectivityManager: ConnectivityManager): Boolean {
        val active = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(active) ?: return false
        return isVpnCapturingAllTraffic(
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            caps.transportInfo?.toString(),
        )
    }

    fun isVpnCapturingAllTraffic(activeIsVpn: Boolean, transportInfo: String?): Boolean =
        activeIsVpn && transportInfo?.contains("bypassable=true") != true

    private const val IFA_F_DADFAILED = 0x08
    private const val IFA_F_TENTATIVE = 0x40

    fun canReuse(caps: NetworkCapabilities?, verifiedRequest: Boolean = false): Boolean = caps != null &&
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && safe(
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), verifiedRequest)

    fun safe(internet: Boolean, validated: Boolean, verifiedRequest: Boolean = false): Boolean =
        !internet || validated || verifiedRequest

    fun samePairedHotspot(pairedPeer: Boolean, freshInformation: Boolean,
                          announcedSsid: String?, currentSsid: String?): Boolean =
        pairedPeer && freshInformation && !announcedSsid.isNullOrBlank() && announcedSsid == currentSsid

    /** A current invitation on the already identified car network can arrive before 0x5703. */
    fun invitationNetworkFailure(knownCar: Boolean, sameNetwork: Boolean, peerMatches: Boolean,
                                 announcedSsid: String?, currentSsid: String?,
                                 hasAddress: Boolean, routeToPeer: Boolean, boundSsid: String? = null): CarWifiFailure? {
        val ssid = currentSsid ?: boundSsid
        return when {
            !knownCar || !sameNetwork || !peerMatches || ssid.isNullOrBlank() -> CarWifiFailure.UNVERIFIED_NETWORK
            (boundSsid != null && boundSsid != ssid) ||
                (!announcedSsid.isNullOrBlank() && announcedSsid != ssid) -> CarWifiFailure.AP_MISMATCH
            !hasAddress -> CarWifiFailure.NO_USABLE_ADDRESS
            !routeToPeer -> CarWifiFailure.NO_INVITATION_ROUTE
            else -> null
        }
    }

    /** Desktop receivers share an internet LAN; their device MAC is not the router's BSSID. */
    fun canReuseDesktop(peerIdentifiedAsDesktop: Boolean, advertisedSsid: String?, currentSsid: String?,
                        hasAddress: Boolean, validated: Boolean): Boolean =
        peerIdentifiedAsDesktop && validated && hasAddress &&
            !advertisedSsid.isNullOrBlank() && advertisedSsid == currentSsid
}
