/*
 * Copyright (C) 2026
 *
 * This file is part of QUIK.
 *
 * QUIK is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * QUIK is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with QUIK.  If not, see <http://www.gnu.org/licenses/>.
 */
package dev.octoshrimpy.quik.common.util

import android.content.Context
import android.telephony.SmsManager
import androidx.annotation.StringRes
import dev.octoshrimpy.quik.R
import dev.octoshrimpy.quik.model.Message

/**
 * Turns the result code saved with a failed message into a reason the user can read: a short one
 * for the message bubble, where several codes share the same text, and a full one for message
 * details.
 *
 * SMS and MMS reuse the same numbers for different errors (eg. 4 is "no service" for SMS, but an
 * HTTP error from the carrier's server for MMS), so the message type is needed to read the code
 */
object SendFailureReasons {

    data class Reason(@StringRes val short: Int, @StringRes val full: Int)

    private val NO_SIGNAL = R.string.send_failure_short_no_signal
    private val NO_DATA = R.string.send_failure_short_no_data
    private val NETWORK = R.string.send_failure_short_network
    private val CARRIER_SETTINGS = R.string.send_failure_short_carrier_settings
    private val SIM = R.string.send_failure_short_sim
    private val NOT_ALLOWED = R.string.send_failure_short_not_allowed
    private val INVALID_MESSAGE = R.string.send_failure_short_invalid_message

    fun reason(isSms: Boolean, errorCode: Int): Reason? = when {
        // QUIK's own codes, the same for sms and mms
        errorCode == Message.ERROR_ATTACHMENT_TOO_LARGE ->
            Reason(R.string.send_failure_short_too_large, R.string.send_failure_attachment_too_large)
        errorCode == Message.ERROR_ATTACHMENT_UNREADABLE ->
            Reason(R.string.send_failure_short_attachment_unreadable, R.string.send_failure_attachment_unreadable)
        errorCode == Message.ERROR_NO_CONFIRMATION ->
            Reason(R.string.send_failure_short_no_confirmation, R.string.send_failure_no_confirmation)
        else -> radioReason(isSms, errorCode)
    }

    private fun radioReason(isSms: Boolean, errorCode: Int): Reason? = when (isSms) {
        true -> when (errorCode) {
            SmsManager.RESULT_ERROR_RADIO_OFF -> Reason(NO_SIGNAL, R.string.send_failure_radio_off)
            SmsManager.RESULT_ERROR_NO_SERVICE -> Reason(NO_SIGNAL, R.string.send_failure_no_service)
            SmsManager.RESULT_RADIO_NOT_AVAILABLE ->
                Reason(NO_SIGNAL, R.string.send_failure_radio_not_available)
            SmsManager.RESULT_NETWORK_REJECT -> Reason(NETWORK, R.string.send_failure_network_reject)
            SmsManager.RESULT_NETWORK_ERROR -> Reason(NETWORK, R.string.send_failure_network_error)
            SmsManager.RESULT_INVALID_SMSC_ADDRESS ->
                Reason(CARRIER_SETTINGS, R.string.send_failure_invalid_smsc)
            SmsManager.RESULT_ERROR_LIMIT_EXCEEDED ->
                Reason(NOT_ALLOWED, R.string.send_failure_limit_exceeded)
            SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE -> Reason(NOT_ALLOWED, R.string.send_failure_fdn)
            SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
            SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED ->
                Reason(NOT_ALLOWED, R.string.send_failure_short_code)
            SmsManager.RESULT_ERROR_NULL_PDU -> Reason(INVALID_MESSAGE, R.string.send_failure_encoding)
            else -> null
        }

        false -> when (errorCode) {
            SmsManager.MMS_ERROR_NO_DATA_NETWORK -> Reason(NO_DATA, R.string.send_failure_mms_no_data)
            SmsManager.MMS_ERROR_DATA_DISABLED -> Reason(NO_DATA, R.string.send_failure_mms_data_disabled)
            SmsManager.MMS_ERROR_UNABLE_CONNECT_MMS ->
                Reason(NETWORK, R.string.send_failure_mms_unable_to_connect)
            SmsManager.MMS_ERROR_HTTP_FAILURE -> Reason(NETWORK, R.string.send_failure_mms_http_failure)
            SmsManager.MMS_ERROR_IO_ERROR -> Reason(NETWORK, R.string.send_failure_mms_io_error)
            SmsManager.MMS_ERROR_INVALID_APN ->
                Reason(CARRIER_SETTINGS, R.string.send_failure_mms_invalid_apn)
            SmsManager.MMS_ERROR_CONFIGURATION_ERROR ->
                Reason(CARRIER_SETTINGS, R.string.send_failure_mms_configuration)
            SmsManager.MMS_ERROR_INVALID_SUBSCRIPTION_ID,
            SmsManager.MMS_ERROR_INACTIVE_SUBSCRIPTION -> Reason(SIM, R.string.send_failure_sim_unavailable)
            else -> null
        }
    }

    /**
     * The short reason [message] failed, for the message bubble, or null if it has no error code
     * or the code isn't one we can explain. Callers fall back to the generic text
     */
    fun short(context: Context, message: Message): String? =
        reasonFor(message)?.let { context.getString(it.short) }

    /**
     * The full reason [message] failed, for message details, or null like [short]
     */
    fun full(context: Context, message: Message): String? =
        reasonFor(message)?.let { context.getString(it.full) }

    private fun reasonFor(message: Message): Reason? =
        message.errorCode
            .takeIf { it != 0 }
            ?.let { reason(message.isSms(), it) }

}
