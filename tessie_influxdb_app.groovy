/**
 *  Tessie to InfluxDB (Home Energy)
 *
 *  Companion to the tessieVehicle driver (the driver is not changed).
 *  Writes to the same entries as hem_tesla_entry.html:
 *    ev_charge,source=home,date=D kwh=..        (every completed day, 0 if no home charge)
 *    ev_charge,source=away,date=D,id=N cost=..,kwh=..
 *    ev_odometer,date=D km=..
 *  Each point is stamped noon UTC of its date, so re-runs overwrite it and
 *  anything typed later in the entry form (newer time) still wins.
 */
import groovy.transform.Field

@Field static final long DAY_MS = 86400000L

definition(
    name: "Tessie to InfluxDB",
    namespace: "sebastienviel",
    author: "Sebastien Viel",
    description: "Sends Tesla charging and odometer data from Tessie to InfluxDB",
    category: "Convenience",
    iconUrl: "",
    iconX2Url: "",
    importUrl: "https://raw.githubusercontent.com/SebastienViel/Tesla/refs/heads/main/tessie_influxdb_app.groovy"
)

preferences {
    page(name: "mainPage", title: "Tessie to InfluxDB", install: true, uninstall: true) {
        section("Vehicle") {
            input "car", "capability.presenceSensor", title: "Tessie vehicle device", required: true
            input "odoUnit", "enum", title: "Driver's distance setting", options: ["K": "Kilometers (K)", "M": "Miles (M)"], defaultValue: "K", required: true
            input "tessieToken", "password", title: "Tessie access token", required: true
        }
        section("InfluxDB") {
            input "influxUrl", "text", title: "Address", defaultValue: "http://192.168.86.2:8087", required: true
            input "influxOrg", "text", title: "Organization", defaultValue: "Viel", required: true
            input "influxBucket", "text", title: "Bucket", defaultValue: "hubitat_daily", required: true
            input "influxToken", "password", title: "API token (write access)", required: true
        }
        section("Options") {
            input "homeLat", "text", title: "Home latitude (blank = hub's location)", required: false
            input "homeLon", "text", title: "Home longitude (blank = hub's location; negative in Canada)", required: false
            input "homeRadius", "number", title: "Home radius (metres)", defaultValue: 200, required: true
            input "importFrom", "text", title: "Import history from (YYYY-MM-DD)", defaultValue: "2024-11-15", required: true
            input "daysBack", "number", title: "Days refreshed each night", defaultValue: 7, required: true
            input "preview", "bool", title: "Preview only (log the lines, write nothing)", defaultValue: true
        }
        section("Actions (tap Done once before using these)") {
            input "btnRun", "button", title: "Run nightly update now"
            input "btnImport", "button", title: "Import history"
            paragraph "Last result: ${state.lastResult ?: 'none yet'}"
        }
    }
}

def installed() { initialize() }
def updated()   { initialize() }

def initialize() {
    unschedule()
    schedule("0 10 0 * * ?", nightly)   // 00:10 every day
}

def appButtonHandler(String btn) {
    if (btn == "btnRun") nightly()
    if (btn == "btnImport") runIn(1, "importHistory")
}

// ---------------- jobs ----------------

def nightly() {
    long last = yesterdayNoon()
    long first = last - ((daysBack ?: 7).toInteger() - 1) * DAY_MS
    List charges = getCharges(first, last)
    if (charges == null) return                      // Tessie failed: write nothing

    List lines = chargeLines(charges, first, last)

    def odo = car.currentValue("odometer")
    if (odo) {
        double km = (odo as double) * (odoUnit == "M" ? 1.609344d : 1d)
        lines << odoLine(dayString(last), km)
    } else {
        log.warn "No odometer value on ${car.displayName}"
    }
    send(lines)
}

def importHistory() {
    long last = yesterdayNoon()
    long first = noon(importFrom.trim())
    List charges = getCharges(first, last)
    if (!charges) {
        note("Import: no charges returned, nothing written")
        return
    }
    // Never write zero days before Tessie's first charge: that would hide meter data
    String earliest = charges.collect { localDay(it.started_at) }.min()
    if (noon(earliest) > first) first = noon(earliest)

    List lines = chargeLines(charges, first, last)

    // Past odometer readings: highest value seen at a charge on each day
    Map odo = [:]
    charges.each { c ->
        String d = localDay(c.started_at)
        if (c.odometer && noon(d) >= first && noon(d) <= last) {
            odo[d] = Math.max((odo[d] ?: 0d) as double, c.odometer as double)
        }
    }
    odo.each { d, km -> lines << odoLine(d, km as double) }
    send(lines)
}

// ---------------- Tessie ----------------

List getCharges(long first, long last) {
    String vin = car.currentValue("vin")
    if (!vin) { note("No VIN on the vehicle device"); return null }
    List result = null
    try {
        httpGet([
            uri: "https://api.tessie.com",
            path: "/${vin}/charges",
            query: [distance_format: "km", format: "json",
                    from: ((first - DAY_MS) / 1000L) as long,
                    to: (now() / 1000L) as long],
            headers: [Authorization: "Bearer ${tessieToken.trim()}"],
            contentType: "application/json",
            timeout: 60
        ]) { resp -> result = resp.data?.results }
    } catch (e) {
        note("Tessie request failed: ${e.message}")
    }
    return result
}

// ---------------- line building ----------------

List chargeLines(List charges, long first, long last) {
    Map home = [:]
    Map awayCount = [:]
    List lines = []
    int homeCount = 0

    charges.sort { it.started_at }.each { c ->
        String d = localDay(c.started_at)
        if (noon(d) < first || noon(d) > last) return
        // energy_used includes charging losses; fall back to energy_added
        double kwh = (c.energy_used ?: c.energy_added ?: 0) as double

        if (isHome(c)) {
            homeCount++
            home[d] = ((home[d] ?: 0d) as double) + kwh
        } else {
            int id = ((awayCount[d] ?: 0) as int) + 1
            awayCount[d] = id
            double cost = (c.cost ?: 0) as double
            if (cost == 0d) log.warn "Away charge ${d} #${id} (${c.location}) has no cost in Tessie"
            String fields = "cost=${fmt(cost)}"
            if (kwh > 0d) fields += ",kwh=${fmt(kwh)}"
            lines << "ev_charge,source=away,date=${d},id=${id} ${fields} ${stamp(d)}".toString()
        }
    }

    int awayTotal = awayCount.values().sum() ?: 0
    log.info "Home point ${homeLatitude()}, ${homeLongitude()}: ${homeCount} home charges, ${awayTotal} away charges"

    for (long t = first; t <= last; t += DAY_MS) {
        String d = dayString(t)
        lines << "ev_charge,source=home,date=${d} kwh=${fmt((home[d] ?: 0d) as double)} ${stamp(d)}".toString()
    }
    return lines
}

String odoLine(String d, double km) {
    return "ev_odometer,date=${d} km=${String.format('%.1f', km)} ${stamp(d)}".toString()
}

double homeLatitude()  { (homeLat?.trim() ?: location.latitude.toString()) as double }
double homeLongitude() { (homeLon?.trim() ?: location.longitude.toString()) as double }

boolean isHome(c) {
    if (c.is_supercharger || c.latitude == null || c.longitude == null) return false
    double p = Math.PI / 180d
    double lat1 = homeLatitude()
    double lon1 = homeLongitude()
    double lat2 = c.latitude as double
    double lon2 = c.longitude as double
    double a = 0.5d - Math.cos((lat2 - lat1) * p) / 2d +
        Math.cos(lat1 * p) * Math.cos(lat2 * p) * (1d - Math.cos((lon2 - lon1) * p)) / 2d
    double metres = 12742000d * Math.asin(Math.sqrt(a))
    return metres <= (homeRadius as double)
}

// ---------------- InfluxDB ----------------

void send(List lines) {
    if (preview) {
        lines.take(200).each { log.info it }
        note("Preview: ${lines.size()} lines built (up to 200 logged), nothing written")
        return
    }
    int sent = 0
    for (batch in lines.collate(500)) {
        try {
            httpPost([
                uri: influxUrl.trim(),
                path: "/api/v2/write",
                query: [org: influxOrg.trim(), bucket: influxBucket.trim(), precision: "s"],
                headers: [Authorization: "Token ${influxToken.trim()}"],
                requestContentType: "text/plain",
                body: batch.join("\n"),
                timeout: 60
            ]) { resp -> sent += batch.size() }
        } catch (e) {
            note("InfluxDB write failed after ${sent} lines: ${e.message}")
            return
        }
    }
    note("Wrote ${sent} lines")
}

// ---------------- helpers ----------------

void note(String msg) {
    state.lastResult = "${new Date().format('yyyy-MM-dd HH:mm', location.timeZone)} - ${msg}".toString()
    log.info msg
}

String fmt(double v) { String.format("%.2f", v) }
long noon(String d) { Date.parse("yyyy-MM-dd HH:mm Z", "${d} 12:00 +0000").time }
long stamp(String d) { (noon(d) / 1000L) as long }
String dayString(long t) { new Date(t).format("yyyy-MM-dd", TimeZone.getTimeZone("UTC")) }
String localDay(epochSeconds) { new Date((epochSeconds as long) * 1000L).format("yyyy-MM-dd", location.timeZone) }
long yesterdayNoon() { noon(new Date().format("yyyy-MM-dd", location.timeZone)) - DAY_MS }
