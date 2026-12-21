package com.lagradost.cloudstream3.ui.account

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.text.Editable
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isGone
import androidx.core.widget.doOnTextChanged
import coil3.ImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.AccountEditDialogBinding
import com.lagradost.cloudstream3.databinding.BottomInputDialogBinding
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.hideProgress
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.showProgress
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout

object AccountHelper {
    private fun View.setRippleForeground() {
        val outValue = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true)
        foreground = context.getDrawable(outValue.resourceId)
    }

    fun showAccountEditDialog(
        context: Context,
        account: DataStoreHelper.Account,
        isNewAccount: Boolean,
        accountEditCallback: (DataStoreHelper.Account) -> Unit,
        accountDeleteCallback: (DataStoreHelper.Account) -> Unit
    ) {
        val binding = AccountEditDialogBinding.inflate(LayoutInflater.from(context), null, false)
        val builder = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setView(binding.root)

        var currentEditAccount = account
        val dialog = builder.show()
        binding.accountImageHolder.requestFocus()

        if (!isLayout(TV or EMULATOR)) {
            binding.accountImageHolder.setRippleForeground()
            binding.editProfilePhotoButtonHolder.setRippleForeground()
        }

        if (!isNewAccount) binding.title.setText(R.string.edit_account)

        // Set up the dialog content
        binding.accountName.text = Editable.Factory.getInstance()?.newEditable(account.name)
        binding.accountName.doOnTextChanged { text, _, _, _ ->
            currentEditAccount = currentEditAccount.copy(name = text?.toString() ?: "")
        }

        // Audit-29 D#22: the default profile (keyIndex 0)
        // is undeletable in the Compose account screen, but
        // this legacy dialog offered delete for it and
        // purged its keys/tokens before re-adding an empty
        // default.
        binding.deleteBtt.isGone = isNewAccount || account.keyIndex == 0
        binding.deleteBtt.setOnClickListener {
            val dialogClickListener = DialogInterface.OnClickListener { _, which ->
                when (which) {
                    DialogInterface.BUTTON_POSITIVE -> {
                        accountDeleteCallback.invoke(account)
                        dialog?.dismissSafe()
                    }

                    DialogInterface.BUTTON_NEGATIVE -> {
                        dialog?.dismissSafe()
                    }
                }
            }

            try {
                AlertDialog.Builder(context).setTitle(R.string.delete).setMessage(
                    context.getString(R.string.delete_message).format(
                        currentEditAccount.name
                    )
                )
                    .setPositiveButton(R.string.delete, dialogClickListener)
                    .setNegativeButton(R.string.cancel, dialogClickListener)
                    .show().setDefaultFocus()
            } catch (t: Throwable) {
                logError(t)
            }
        }

        binding.cancelBtt.setOnClickListener {
            dialog?.dismissSafe()
        }

        // Handle the profile picture and its interactions
        binding.accountImage.loadImage(account.image)
        binding.accountImageHolder.setOnClickListener {
            // Roll the image forwards once
            currentEditAccount = currentEditAccount.copy(customImage = null)
            currentEditAccount =
                currentEditAccount.copy(defaultImageIndex = (currentEditAccount.defaultImageIndex + 1) % DataStoreHelper.profileImages.size)
            binding.accountImage.loadImage(currentEditAccount.image)
        }

        // Handle applying changes
        binding.applyBtt.setOnClickListener {
            accountEditCallback.invoke(currentEditAccount)
            dialog.dismissSafe()
        }

        binding.editProfilePhotoButtonHolder.setOnClickListener {
            val builder = AlertDialog.Builder(context, R.style.AlertDialogCustom)
            val sheetBinding = BottomInputDialogBinding.inflate(LayoutInflater.from(context))
            builder.setView(sheetBinding.root)
            val dialog = builder.create()
            dialog.show()

            sheetBinding.apply {
                text1.text = context.getString(R.string.edit_profile_image_title)
                nginxTextInput.hint = context.getString(R.string.edit_profile_image_hint)

                applyBtt.setOnClickListener {
                    val url = sheetBinding.nginxTextInput.text.toString()
                    if (url.isEmpty()) {
                        showToast(R.string.edit_profile_image_error_empty, Toast.LENGTH_SHORT)
                        return@setOnClickListener
                    }
                    applyBtt.showProgress()
                    val imageLoader = ImageLoader(context)
                    val request = ImageRequest.Builder(context)
                        .data(url)
                        .allowHardware(false)
                        .listener(
                            onSuccess = { _, _ ->
                                currentEditAccount = currentEditAccount.copy(customImage = url)
                                binding.accountImage.loadImage(url)
                                showToast(
                                    R.string.edit_profile_image_success,
                                    Toast.LENGTH_SHORT
                                )
                                dialog.dismissSafe()
                            },
                            onError = { _, _ ->
                                showToast(
                                    R.string.edit_profile_image_error_invalid,
                                    Toast.LENGTH_SHORT
                                )
                                applyBtt.hideProgress()
                            },
                            onCancel = {
                                applyBtt.hideProgress()
                            }
                        )
                        .build()
                    imageLoader.enqueue(request)
                }
                sheetBinding.cancelBtt.setOnClickListener {
                    dialog.dismissSafe()
                }
            }
        }
    }

    fun Activity?.showAccountSelectLinear() {
        val activity = this as? MainActivity ?: return
        activity.navigate(
            R.id.accountSelectActivity,
            AccountSelectActivity2.internalLaunchBundle()
        )
        
    }
}