package vn.unlimit.vpngate.dialog

import android.app.Dialog
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import androidx.sqlite.db.SimpleSQLiteQuery
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.gson.Gson
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.databinding.LayoutFilterDialogBinding
import vn.unlimit.vpngate.models.VPNGateConnectionList
import vn.unlimit.vpngate.utils.SpinnerInit
import vn.unlimit.vpngate.utils.SpinnerInit.OnItemSelectedIndexListener

class FilterBottomSheetDialog : BottomSheetDialogFragment() {
    companion object {
        private const val ARG_FILTER = "arg_filter"
        private const val ALL_COUNTRIES_LABEL = "Semua Negara"
        const val TAG = "FilterBottomSheetDialog"

        @JvmStatic
        fun newInstance(filter: VPNGateConnectionList.Filter?): FilterBottomSheetDialog {
            return FilterBottomSheetDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_FILTER, Gson().toJson(filter))
                }
            }
        }
    }

    private var mFilter = VPNGateConnectionList.Filter()
    private lateinit var binding: LayoutFilterDialogBinding
    var onButtonClickListener: OnButtonClickListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(
            STYLE_NORMAL,
            com.google.android.material.R.style.Theme_MaterialComponents_DayNight_BottomSheetDialog
        )
        mFilter = arguments?.getString(ARG_FILTER)?.let {
            try {
                Gson().fromJson(it, VPNGateConnectionList.Filter::class.java)
            } catch (_: Exception) {
                null
            }
        } ?: VPNGateConnectionList.Filter()
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = BottomSheetDialog(
            requireActivity(),
            com.google.android.material.R.style.Theme_MaterialComponents_DayNight_BottomSheetDialog
        )
        dialog.setOnShowListener { localDialog ->
            val d = localDialog as BottomSheetDialog
            val bottomSheet = d.findViewById<FrameLayout>(
                com.google.android.material.R.id.design_bottom_sheet
            ) ?: return@setOnShowListener
            bottomSheet.setBackgroundColor(Color.TRANSPARENT)
            BottomSheetBehavior.from(bottomSheet).state = BottomSheetBehavior.STATE_EXPANDED
        }
        return dialog
    }

    private val applyButtonClickListener = View.OnClickListener {
        if (!binding.chbFilterTcp.isChecked &&
            !binding.chbFilterUdp.isChecked &&
            !binding.chbFilterL2tp.isChecked &&
            !binding.chbFilterSstp.isChecked
        ) {
            Toast.makeText(
                context,
                resources.getString(R.string.must_check_at_least_1_protocol),
                Toast.LENGTH_SHORT
            ).show()
            return@OnClickListener
        }
        mFilter.isShowTCP = binding.chbFilterTcp.isChecked
        mFilter.isShowUDP = binding.chbFilterUdp.isChecked
        mFilter.isShowL2TP = binding.chbFilterL2tp.isChecked
        mFilter.isShowSSTP = binding.chbFilterSstp.isChecked
        mFilter.ping = binding.txtPing.text.toString().toIntOrNull()
        mFilter.speed = binding.txtSpeed.text.toString().toIntOrNull()
        mFilter.sessionCount = binding.txtSession.text.toString().toIntOrNull()
        onButtonClickListener?.onButtonClick(mFilter)
        dismiss()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val themedContext = ContextThemeWrapper(
            requireContext(),
            com.google.android.material.R.style.Theme_MaterialComponents_DayNight_BottomSheetDialog
        )
        val themedInflater = inflater.cloneInContext(themedContext)
        binding = LayoutFilterDialogBinding.inflate(themedInflater, container, false)
        binding.btnReset.setOnClickListener {
            onButtonClickListener?.onButtonClick(null)
            dismiss()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.chbFilterL2tp.visibility = View.GONE
        }
        binding.btnApply.setOnClickListener(applyButtonClickListener)
        bindData(themedContext)
        return binding.root
    }

    private fun bindData(themedContext: ContextThemeWrapper) {
        val listOperator = resources.getStringArray(R.array.number_filter_operator)
        val listOperatorEnum = VPNGateConnectionList.NumberFilterOperator.entries.toTypedArray()

        // 1. Dropdown Negara otomatis dari Room DB
        val dbCountries = try {
            App.instance?.vpnGateItemDao
                ?.filterAndSort(SimpleSQLiteQuery("SELECT * FROM vpngateitem"))
                .orEmpty()
                .mapNotNull { it.countryLong?.trim()?.takeIf { name -> name.isNotEmpty() } }
                .distinct()
                .sorted()
        } catch (_: Exception) {
            emptyList()
        }

        val countryOptions = (listOf(ALL_COUNTRIES_LABEL) + dbCountries).toTypedArray()
        val selectedCountry = mFilter.country?.takeIf { it in dbCountries } ?: ALL_COUNTRIES_LABEL

        SpinnerInit(themedContext, binding.spinnerFilterCountry).apply {
            setStringArray(countryOptions, selectedCountry)
            onItemSelectedIndexListener = object : OnItemSelectedIndexListener {
                override fun onItemSelected(name: String?, index: Int) {
                    mFilter.country = if (index == 0 || name == ALL_COUNTRIES_LABEL) null else name
                }
            }
        }

        // 2. Protokol Chips
        binding.chbFilterTcp.isChecked = mFilter.isShowTCP
        binding.chbFilterUdp.isChecked = mFilter.isShowUDP
        binding.chbFilterL2tp.isChecked =
            mFilter.isShowL2TP && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
        binding.chbFilterSstp.isChecked = mFilter.isShowSSTP

        // 3. Angka Ping / Speed / Session
        mFilter.ping?.let { binding.txtPing.setText(it.toString()) }
        mFilter.speed?.let { binding.txtSpeed.setText(it.toString()) }
        mFilter.sessionCount?.let { binding.txtSession.setText(it.toString()) }

        SpinnerInit(themedContext, binding.spinnerPingOperator).apply {
            setStringArray(listOperator, listOperator[listOperatorEnum.indexOf(mFilter.pingFilterOperator)])
            onItemSelectedIndexListener = object : OnItemSelectedIndexListener {
                override fun onItemSelected(name: String?, index: Int) {
                    mFilter.pingFilterOperator = listOperatorEnum[index]
                }
            }
        }

        SpinnerInit(themedContext, binding.spinnerSpeedOperator).apply {
            setStringArray(listOperator, listOperator[listOperatorEnum.indexOf(mFilter.speedFilterOperator)])
            onItemSelectedIndexListener = object : OnItemSelectedIndexListener {
                override fun onItemSelected(name: String?, index: Int) {
                    mFilter.speedFilterOperator = listOperatorEnum[index]
                }
            }
        }

        SpinnerInit(themedContext, binding.spinnerSessionOperator).apply {
            setStringArray(listOperator, listOperator[listOperatorEnum.indexOf(mFilter.sessionCountFilterOperator)])
            onItemSelectedIndexListener = object : OnItemSelectedIndexListener {
                override fun onItemSelected(name: String?, index: Int) {
                    mFilter.sessionCountFilterOperator = listOperatorEnum[index]
                }
            }
        }
    }

    interface OnButtonClickListener {
        fun onButtonClick(filter: VPNGateConnectionList.Filter?)
    }
}