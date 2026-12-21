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

import android.telephony.SmsManager
import dev.octoshrimpy.quik.R
import dev.octoshrimpy.quik.model.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SendFailureReasonsTest {

    @Test
    fun sameCodeMeansDifferentThingsForSmsAndMms() {
        // 4 is RESULT_ERROR_NO_SERVICE for sms, and MMS_ERROR_HTTP_FAILURE for mms
        assertEquals(4, SmsManager.RESULT_ERROR_NO_SERVICE)
        assertEquals(4, SmsManager.MMS_ERROR_HTTP_FAILURE)

        assertEquals(
            SendFailureReasons.Reason(R.string.send_failure_short_no_signal, R.string.send_failure_no_service),
            SendFailureReasons.reason(true, 4))
        assertEquals(
            SendFailureReasons.Reason(R.string.send_failure_short_network, R.string.send_failure_mms_http_failure),
            SendFailureReasons.reason(false, 4))
    }

    @Test
    fun relatedCodesShareAShortReasonButKeepTheirFullReason() {
        val radioOff = SendFailureReasons.reason(true, SmsManager.RESULT_ERROR_RADIO_OFF)!!
        val noService = SendFailureReasons.reason(true, SmsManager.RESULT_ERROR_NO_SERVICE)!!
        assertEquals(R.string.send_failure_short_no_signal, radioOff.short)
        assertEquals(radioOff.short, noService.short)
        assertNotEquals(radioOff.full, noService.full)

        val noData = SendFailureReasons.reason(false, SmsManager.MMS_ERROR_NO_DATA_NETWORK)!!
        val dataOff = SendFailureReasons.reason(false, SmsManager.MMS_ERROR_DATA_DISABLED)!!
        assertEquals(R.string.send_failure_short_no_data, noData.short)
        assertEquals(noData.short, dataOff.short)
        assertNotEquals(noData.full, dataOff.full)
    }

    @Test
    fun quiksOwnCodesMeanTheSameForSmsAndMms() {
        for (isSms in listOf(true, false)) {
            assertEquals(R.string.send_failure_short_too_large,
                SendFailureReasons.reason(isSms, Message.ERROR_ATTACHMENT_TOO_LARGE)?.short)
            assertEquals(R.string.send_failure_short_attachment_unreadable,
                SendFailureReasons.reason(isSms, Message.ERROR_ATTACHMENT_UNREADABLE)?.short)
            assertEquals(R.string.send_failure_short_no_confirmation,
                SendFailureReasons.reason(isSms, Message.ERROR_NO_CONFIRMATION)?.short)
        }
    }

    @Test
    fun unknownCodesHaveNoReason() {
        // callers fall back to the generic text and show the raw code
        assertNull(SendFailureReasons.reason(true, SmsManager.RESULT_ERROR_GENERIC_FAILURE))
        assertNull(SendFailureReasons.reason(false, SmsManager.MMS_ERROR_UNSPECIFIED))
        assertNull(SendFailureReasons.reason(true, 12345))
    }
}
