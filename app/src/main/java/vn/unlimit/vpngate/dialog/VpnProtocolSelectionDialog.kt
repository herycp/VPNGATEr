package vn.unlimit.vpngate.dialog

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.updatePadding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.databinding.DialogVpnProtocolSelectionBinding
import vn.unlimit.vpngate.models.PaidServer
import vn.unlimit.vpngate.models.VPNGateConnection
import vn.unlimit.vpngate.utils.InsetUtils

/**
 * Bottom sheet dialog for selecting VPN protocol (SoftEther, OpenVPN, MS-SSTP)
 */
class VpnProtocolSelectionDialog : BottomSheetDialogFragment() {

    private var _binding: DialogVpnProtocolSelectionBinding? = null
    private val binding get() = _binding!!

    private var listener: ProtocolSelectionListener? = null
    private var isSoftEtherAvailable: Boolean = true

    private var serverName: String = ""
    private var serverCountry: String = ""
    private var tcpPort: Int = 0
    private var udpPort: Int = 0
    private var seTcpPort: Int = 0
    private var seUdpPort: Int = 0
    private var sstpSupport: Boolean = false
    private var isUdpOnly: Boolean = false
    private var hasOvpnData: Boolean = false

    interface ProtocolSelectionListener {
        fun onProtocolSelected(protocol: VpnProtocol)
    }

    enum class VpnProtocol {
        OPENVPN_TCP,
        OPENVPN_UDP,
        SOFTEther_TCP,
        SOFTEther_UDP,
        MS_SSTP
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NORMAL, com.google.android.material.R.style.Theme_Material3_DayNight_BottomSheetDialog)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogVpnProtocolSelectionBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyWindowInsets()
        setupUI()
        setupClickListeners()
    }

    override fun onStart() {
        super.onStart()

        val bottomSheetDialog = dialog as? BottomSheetDialog ?: return
        val bottomSheet = bottomSheetDialog.findViewById<FrameLayout>(
            com.google.android.material.R.id.design_bottom_sheet
        ) ?: return

        BottomSheetBehavior.from(bottomSheet).apply {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }

        bottomSheet.post {
            val availableHeight = resources.displayMetrics.heightPixels
            if (bottomSheet.height >= availableHeight) {
                bottomSheet.layoutParams = bottomSheet.layoutParams.apply {
                    height = availableHeight
                }
            }
        }
    }

    private fun setupUI() {
        binding.txtServerName.text = serverName
        binding.txtServerLocation.text = serverCountry

        // 1. SoftEther TCP (Default Port 443)
        val effectiveSeTcpPort = if (seTcpPort > 0) seTcpPort else 443
        if (isSoftEtherAvailable) {
            binding.cardSoftEtherTcp.visibility = View.VISIBLE
            binding.txtSoftEtherTcpStatus.text = getString(R.string.protocol_available_port, effectiveSeTcpPort)
        } else {
            binding.cardSoftEtherTcp.visibility = View.GONE
        }

        // 2. SoftEther UDP (RUDP)
        val effectiveSeUdpPort = if (seUdpPort > 0) seUdpPort else 443
        if (isSoftEtherAvailable) {
            binding.cardSoftEtherUdp.visibility = View.VISIBLE
            binding.txtSoftEtherUdpStatus.text = getString(R.string.protocol_available_port, effectiveSeUdpPort)
            binding.txtSoftEtherUdpTitle.text = getString(R.string.softether_vpn_udp)
        } else {
            binding.cardSoftEtherUdp.visibility = View.GONE
        }

        // 3. OpenVPN TCP
        if (tcpPort > 0) {
            binding.cardOpenVpnTcp.visibility = View.VISIBLE
            binding.txtOpenVpnTcpStatus.text = getString(R.string.protocol_available_port, tcpPort)
        } else if (hasOvpnData && udpPort == 0) {
            binding.cardOpenVpnTcp.visibility = View.VISIBLE
            binding.txtOpenVpnTcpStatus.text = "Auto (Config)"
        } else {
            binding.cardOpenVpnTcp.visibility = View.GONE
        }

        // 4. OpenVPN UDP
        if (udpPort > 0) {
            binding.cardOpenVpnUdp.visibility = View.VISIBLE
            binding.txtOpenVpnUdpStatus.text = getString(R.string.protocol_available_port, udpPort)
        } else {
            binding.cardOpenVpnUdp.visibility = View.GONE
        }

        // 5. MS-SSTP (Default Port 443)
        val effectiveSstpPort = if (seTcpPort > 0) seTcpPort else 443
        if (sstpSupport || isSoftEtherAvailable) {
            binding.cardMsSstp.visibility = View.VISIBLE
            binding.txtMsSstpStatus.text = getString(R.string.protocol_available_port, effectiveSstpPort)
        } else {
            binding.cardMsSstp.visibility = View.GONE
        }
    }

    private fun applyWindowInsets() {
        val initialBottomPadding = binding.contentContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.scrollContent) { view, windowInsets ->
            val systemBars = InsetUtils.getSystemBarsInsets(windowInsets)
            binding.contentContainer.updatePadding(bottom = initialBottomPadding + systemBars.bottom)
            view.updatePadding(bottom = 0)
            windowInsets
        }
    }

    private fun setupClickListeners() {
        binding.cardOpenVpnTcp.setOnClickListener {
            if (tcpPort > 0 || hasOvpnData) {
                listener?.onProtocolSelected(VpnProtocol.OPENVPN_TCP)
                dismiss()
            } else {
                Toast.makeText(context, R.string.openvpn_tcp_not_available, Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardOpenVpnUdp.setOnClickListener {
            if (udpPort > 0) {
                listener?.onProtocolSelected(VpnProtocol.OPENVPN_UDP)
                dismiss()
            } else {
                Toast.makeText(context, R.string.openvpn_udp_not_available, Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardSoftEtherTcp.setOnClickListener {
            if (isSoftEtherAvailable) {
                listener?.onProtocolSelected(VpnProtocol.SOFTEther_TCP)
                dismiss()
            } else {
                Toast.makeText(context, R.string.softether_not_available, Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardSoftEtherUdp.setOnClickListener {
            if (isSoftEtherAvailable) {
                listener?.onProtocolSelected(VpnProtocol.SOFTEther_UDP)
                dismiss()
            } else {
                Toast.makeText(context, R.string.softether_not_available, Toast.LENGTH_SHORT).show()
            }
        }

        binding.cardMsSstp.setOnClickListener {
            listener?.onProtocolSelected(VpnProtocol.MS_SSTP)
            dismiss()
        }
    }

    fun setSoftEtherAvailable(available: Boolean) {
        this.isSoftEtherAvailable = available
    }

    fun setProtocolSelectionListener(listener: ProtocolSelectionListener) {
        this.listener = listener
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        const val TAG = "VpnProtocolSelectionDialog"

        fun newInstance(
            connection: VPNGateConnection?,
            isSoftEtherAvailable: Boolean = true
        ): VpnProtocolSelectionDialog {
            return VpnProtocolSelectionDialog().apply {
                serverName = connection?.calculateHostName ?: ""
                serverCountry = connection?.countryLong ?: ""
                tcpPort = connection?.tcpPort ?: 0
                udpPort = connection?.udpPort ?: 0
                seTcpPort = if ((connection?.seTcpPort ?: 0) > 0) connection!!.seTcpPort else 443
                seUdpPort = if ((connection?.seUdpPort ?: 0) > 0) connection!!.seUdpPort else 443
                sstpSupport = connection?.isSSTPSupport() == true
                isUdpOnly = connection?.isUdpOnly == true
                hasOvpnData = !connection?.openVpnConfigData.isNullOrEmpty()
                setSoftEtherAvailable(isSoftEtherAvailable)
            }
        }

        fun newInstance(
            server: PaidServer?,
            isSoftEtherAvailable: Boolean = true
        ): VpnProtocolSelectionDialog {
            return VpnProtocolSelectionDialog().apply {
                serverName = server?.serverDomain ?: ""
                serverCountry = server?.serverLocation ?: ""
                tcpPort = server?.tcpPort ?: 0
                udpPort = server?.udpPort ?: 0
                seTcpPort = server?.tcpPort ?: 0
                seUdpPort = server?.udpPort ?: 0
                sstpSupport = server?.isSSTPSupport() == true
                isUdpOnly = server?.isUdpOnly == true
                hasOvpnData = true
                setSoftEtherAvailable(isSoftEtherAvailable)
            }
        }
    }
}