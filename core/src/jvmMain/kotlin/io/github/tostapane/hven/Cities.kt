// Finds the time zone of a city: names shared by several places, then cities without a zone of their own,
// then the names in the time zone database ("Asia/Tokyo" is Tokyo).
package io.github.tostapane.hven

import java.time.ZoneId

// The bare name is refused. "Portland Oregon" or "Portland, Oregon" works.
internal val sharedNames = mapOf(
    "Birmingham" to mapOf("England" to "Europe/London", "Alabama" to "America/Chicago"),
    "Cambridge" to mapOf("England" to "Europe/London", "Massachusetts" to "America/New_York"),
    "Cordoba" to mapOf("Argentina" to "America/Argentina/Cordoba", "Spain" to "Europe/Madrid"),
    "Hyderabad" to mapOf("India" to "Asia/Kolkata", "Pakistan" to "Asia/Karachi"),
    "Kingston" to mapOf("Jamaica" to "America/Jamaica", "Ontario" to "America/Toronto"),
    "Portland" to mapOf("Oregon" to "America/Los_Angeles", "Maine" to "America/New_York"),
    "San Jose" to mapOf("California" to "America/Los_Angeles", "Costa Rica" to "America/Costa_Rica"),
    "San Juan" to mapOf("Puerto Rico" to "America/Puerto_Rico", "Argentina" to "America/Argentina/San_Juan"),
    "Victoria" to mapOf("British Columbia" to "America/Vancouver", "Australia" to "Australia/Melbourne", "Seychelles" to "Indian/Mahe"),
)

internal val cityZones = mapOf(
    "America/Los_Angeles" to "San Francisco, Seattle, Las Vegas, San Diego, Sacramento",
    "America/Denver" to "Salt Lake City, Albuquerque",
    "America/Chicago" to "Houston, Dallas, Austin, San Antonio, New Orleans, Minneapolis, Nashville",
    "America/New_York" to "New York City, Washington, Washington DC, Boston, Miami, Orlando, Atlanta, Philadelphia, Pittsburgh",
    "America/Toronto" to "Montreal, Ottawa, Quebec City",
    "America/Edmonton" to "Calgary",
    "America/Sao_Paulo" to "Rio de Janeiro, Brasilia",
    "Europe/Rome" to "Milan, Naples, Florence, Venice, Turin, Bologna",
    "Europe/Berlin" to "Munich, Frankfurt, Hamburg, Cologne",
    "Europe/Madrid" to "Barcelona, Seville",
    "Europe/Zurich" to "Geneva, Basel",
    "Europe/Paris" to "Lyon, Marseille, Nice",
    "Europe/Lisbon" to "Porto",
    "Europe/London" to "Edinburgh, Glasgow, Manchester, Liverpool, Cardiff",
    "Europe/Warsaw" to "Krakow",
    "Europe/Moscow" to "Saint Petersburg",
    "Europe/Istanbul" to "Ankara",
    "Asia/Dubai" to "Abu Dhabi",
    "Asia/Qatar" to "Doha",
    "Asia/Riyadh" to "Jeddah, Mecca",
    "Asia/Shanghai" to "Beijing, Shenzhen, Guangzhou",
    "Asia/Tokyo" to "Osaka, Kyoto",
    "Asia/Kolkata" to "India, Mumbai, Delhi, New Delhi, Bangalore, Bengaluru, Chennai, Pune",
    "Asia/Ho_Chi_Minh" to "Hanoi, Ho Chi Minh City",
    "Asia/Makassar" to "Bali, Denpasar",
    "Asia/Karachi" to "Islamabad, Lahore",
    "Africa/Johannesburg" to "Cape Town, Durban, Pretoria",
    "Pacific/Auckland" to "Wellington",
)

// Case, accents and punctuation don't matter: "St. John's" is the database's St_Johns.
private fun cityKey(name: String) = normalize(name.replace("'", "").replace("’", "").replace(",", " "))

private val cities = cityZones.flatMap { (zone, names) -> names.split(", ").map { cityKey(it) to zone } }.toMap()

// Never guesses: an unknown region ("London, Ontario") is an error, not the city without its region.
internal fun zoneOf(place: String): ZoneId {
    val key = cityKey(place)
    sharedNames.entries.find { (name, _) -> key == cityKey(name) || key.startsWith(cityKey(name) + " ") }?.let { (name, places) ->
        val zone = places.entries.find { (region, _) -> key == cityKey("$name $region") }?.value
        require(zone != null) { "Several places are called $name: ${places.keys.joinToString { "$name $it" }}. Ask the user which one." }
        return ZoneId.of(zone)
    }
    cities[key]?.let { return ZoneId.of(it) }
    val zones = ZoneId.getAvailableZoneIds().filter { !it.startsWith("Etc/") && !it.startsWith("SystemV/") && cityKey(it.substringAfterLast('/')) == key }
        .sorted().map { ZoneId.of(it) }
    require(zones.isNotEmpty()) { "Unknown place '$place'. Give only the name of a major city in the same time zone." }
    require(zones.distinctBy { it.rules }.size == 1) { "Several time zones match '$place'. Give a major city." }
    return zones.first()
}
