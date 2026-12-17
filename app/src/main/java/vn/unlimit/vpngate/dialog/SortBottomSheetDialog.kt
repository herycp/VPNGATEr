package vn.unlimit.vpngate.dialog

import android.app.Dialog
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import vn.unlimit.vpngate.R
import vn.unlimit.vpngate.databinding.LayoutSortBottomDialogBinding
import vn.unlimit.vpngate.models.VPNGateConnectionList

class SortBottomSheetDialog : BottomSheetDialogFragment(), View.OnClickListener {
    private var mSortProperty: String? = null
    private var mSortType = VPNGateConnectionList.ORDER.ASC
    private var onApplyClickListener: OnApplyClickListener? = null
    private lateinit var binding: LayoutSortBottomDialogBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(
            STYLE_NORMAL,
            com.google.android.material.R.style.Theme_MaterialComponents_DayNight_BottomSheetDialog
        )
        mSortProperty = requireArguments().getString(PROPERTY_KEY)
        mSortType = requireArguments().getInt(TYPE_KEY)
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val dialog = BottomSheetDialog(
            requireActivity(),
            com.google.android.material.R.style.Theme_MaterialComponents_DayNight_BottomSheetDialog
        )
        dialog.setOnShowListener { dia ->
            val d = dia as BottomSheetDialog
            val bottomSheet = d.findViewById<FrameLayout>(
                com.google.android.material.R.id.design_bottom_sheet
            ) ?: return@setOnShowListener
            bottomSheet.setBackgroundColor(Color.TRANSPARENT)
            BottomSheetBehavior.from(bottomSheet).state = BottomSheetBehavior.STATE_EXPANDED
        }
        return dialog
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
        binding = LayoutSortBottomDialogBinding.inflate(themedInflater, container, false)
        binding.btnApply.setOnClickListener(this)
        fillSelection()

        binding.chipGroupProperty.setOnCheckedStateChangeListener { _, checkedIds ->
            mSortProperty = when (checkedIds.firstOrNull()) {
                R.id.radio_session -> VPNGateConnectionList.SortProperty.SESSION
                R.id.radio_country -> VPNGateConnectionList.SortProperty.COUNTRY
                R.id.radio_speed -> VPNGateConnectionList.SortProperty.SPEED
                R.id.radio_ping -> VPNGateConnectionList.SortProperty.PING
                R.id.radio_uptime -> VPNGateConnectionList.SortProperty.UPTIME
                R.id.radio_score -> VPNGateConnectionList.SortProperty.SCORE
                else -> ""
            }
        }

        binding.chipGroupSortType.setOnCheckedStateChangeListener { _, checkedIds ->
            mSortType = if (checkedIds.firstOrNull() == R.id.radio_sort_type_desc) {
                VPNGateConnectionList.ORDER.DESC
            } else {
                VPNGateConnectionList.ORDER.ASC
            }
        }
        return binding.root
    }

    private fun fillSelection() {
        when (mSortProperty) {
            VPNGateConnectionList.SortProperty.SESSION -> binding.chipGroupProperty.check(R.id.radio_session)
            VPNGateConnectionList.SortProperty.COUNTRY -> binding.chipGroupProperty.check(R.id.radio_country)
            VPNGateConnectionList.SortProperty.SPEED -> binding.chipGroupProperty.check(R.id.radio_speed)
            VPNGateConnectionList.SortProperty.PING -> binding.chipGroupProperty.check(R.id.radio_ping)
            VPNGateConnectionList.SortProperty.SCORE -> binding.chipGroupProperty.check(R.id.radio_score)
            VPNGateConnectionList.SortProperty.UPTIME -> binding.chipGroupProperty.check(R.id.radio_uptime)
        }

        if (mSortType == VPNGateConnectionList.ORDER.DESC) {
            binding.chipGroupSortType.check(R.id.radio_sort_type_desc)
        } else {
            binding.chipGroupSortType.check(R.id.radio_sort_type_asc)
        }
    }

    fun setOnApplyClickListener(inOnApplyClickListener: OnApplyClickListener?) {
        onApplyClickListener = inOnApplyClickListener
    }

    override fun onClick(view: View) {
        if (view == binding.btnApply && onApplyClickListener != null) {
            onApplyClickListener!!.onApplyClick(mSortProperty, mSortType)
        }
        dismiss()
    }

    interface OnApplyClickListener {
        fun onApplyClick(sortProperty: String?, sortType: Int)
    }

    companion object {
        private const val PROPERTY_KEY = "PROPERTY_KEY"
        private const val TYPE_KEY = "TYPE_KEY"
        const val TAG = "SortBottomSheetDialog"

        fun newInstance(sortProperty: String?, sortType: Int): SortBottomSheetDialog {
            return SortBottomSheetDialog().apply {
                arguments = Bundle().apply {
                    putString(PROPERTY_KEY, sortProperty)
                    putInt(TYPE_KEY, sortType)
                }
            }
        }
    }
}