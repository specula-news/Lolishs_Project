package app.lumen.player.util

import app.lumen.player.R

/** Settings › Appearance › Font: the Lolish fonts, or one of ten popular Google Fonts (SIL OFL). */
object Fonts {
	/** id (saved), name shown in Settings, style laid over the theme (null = the theme's own fonts). */
	data class Choice(val id: String, val label: String, val overlay: Int?)

	val ALL = listOf(
		Choice("lolish", "Lolish (DM Sans)", null),
		Choice("roboto", "Roboto", R.style.Font_Roboto),
		Choice("opensans", "Open Sans", R.style.Font_OpenSans),
		Choice("montserrat", "Montserrat", R.style.Font_Montserrat),
		Choice("lato", "Lato", R.style.Font_Lato),
		Choice("poppins", "Poppins", R.style.Font_Poppins),
		Choice("inter", "Inter", R.style.Font_Inter),
		Choice("oswald", "Oswald", R.style.Font_Oswald),
		Choice("raleway", "Raleway", R.style.Font_Raleway),
		Choice("nunito", "Nunito", R.style.Font_Nunito),
		Choice("playfair", "Playfair Display", R.style.Font_Playfair),
	)

	fun of(id: String?): Choice = ALL.firstOrNull { it.id == id } ?: ALL.first()
}
