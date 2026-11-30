package app.ptgallery.ui.auth

import com.google.i18n.phonenumbers.NumberParseException
import com.google.i18n.phonenumbers.PhoneNumberUtil
import java.util.Locale

data class Country(val region: String, val name: String, val dialCode: Int)

object PhoneNumbers {
    private val util by lazy { PhoneNumberUtil.getInstance() }

    fun countries(locale: Locale = Locale.getDefault()): List<Country> = util.supportedRegions
        .map { region ->
            Country(region, Locale.Builder().setRegion(region).build().getDisplayCountry(locale), util.getCountryCodeForRegion(region))
        }
        .filter { it.name.isNotBlank() }
        .sortedBy { it.name }

    fun defaultRegion(): String = Locale.getDefault().country.takeIf { it in util.supportedRegions } ?: "US"

    /** @return the number in E.164 form, or null if it is not a valid number. */
    fun toE164(region: String, input: String): String? = try {
        val parsed = util.parse(input.trim(), region)
        if (util.isValidNumber(parsed)) util.format(parsed, PhoneNumberUtil.PhoneNumberFormat.E164) else null
    } catch (_: NumberParseException) {
        null
    }
}
