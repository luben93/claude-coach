package coach

/** "5:42" from seconds per kilometre. */
fun formatPace(secondsPerKm: Int): String =
    "${secondsPerKm / 60}:${(secondsPerKm % 60).toString().padStart(2, '0')}"
