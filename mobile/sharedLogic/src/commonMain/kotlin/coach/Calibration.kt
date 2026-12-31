package coach

/**
 * A guided ski session that labels its own recording: the voice says which technique to use, and the
 * section changes in the recording say when. Two rounds, so detection can be trained on one and tested on the other.
 */
fun skiCalibration(date: String, swedish: Boolean): Session {
    fun t(english: String, inSwedish: String) = if (swedish) inSwedish else english
    val techniques = listOf(
        Triple(Gear.DoublePoling, 60, t("Find a flat stretch.", "Leta upp ett plant parti.")),
        Triple(Gear.KickDoublePoling, 60, t("Flat or slightly uphill.", "Plant eller svagt uppför.")),
        Triple(Gear.Diagonal, 60, t("Find a gentle uphill.", "Leta upp en svag uppförsbacke.")),
        Triple(Gear.Herringbone, 30, t("Find a steep uphill.", "Leta upp en brant uppförsbacke.")),
        Triple(Gear.Glide, 20, t("Find a downhill, and glide without poling.", "Leta upp en nedförsbacke och glid utan att staka.")),
    )
    val round = techniques.flatMap { (gear, seconds, place) ->
        val name = gear.spoken(swedish)
        listOf(
            Step(t("Get ready for ", "Gör dig redo för ") + name.lowercase(), Measure(MeasureType.Time, 60.0), rest = true, cue = place),
            Step(name, Measure(MeasureType.Time, seconds.toDouble()), gear = gear),
        )
    }
    return Session("ski-calibration", date, Sport.ClassicSki, t("Ski calibration", "Skidkalibrering"), steps = round + round)
}
