// Tapo P316M Matter Power Strip - parent driver v1.0.9
// No energy monitoring: no energy capability, subscriptions, reads, decoding or events.
// Power reporting is opt-in to preserve the stable switch-only diagnostic baseline.
// Avoids persistent state writes, aggregate scheduling and duplicate child events in parse().
// Physically verify critical aquarium loads before changing hub device control.

metadata {
    definition(name: "Tapo P316M Matter Power Strip", namespace: "codex", author: "OpenAI") {
        capability "Switch"
        capability "Power Meter"
        capability "Voltage Measurement"
        capability "CurrentMeter"
        capability "Refresh"
        capability "Configuration"
        capability "Initialize"
        attribute "driverVersion", "string"
        command "discover"
        command "allOn"
        command "allOff"
        command "onOutlet", [[name: "Outlet number", type: "NUMBER", description: "1 through 6"]]
        command "offOutlet", [[name: "Outlet number", type: "NUMBER", description: "1 through 6"]]
        command "toggleOutlet", [[name: "Outlet number", type: "NUMBER", description: "1 through 6"]]
        command "setOutletName", [[name: "Outlet number", type: "NUMBER"], [name: "Name", type: "STRING"]]
    }
    preferences {
        input name: "endpointList", type: "string", title: "Outlet Matter endpoints", description: "Comma-separated endpoint IDs. Discover fills this from the device when available.", defaultValue: "1,2,3,4,5,6"
        input name: "enableScheduledRefresh", type: "bool", title: "Enable scheduled power refresh", description: "Optional backup polling when power reports are delayed. Matter subscriptions continue even when disabled.", defaultValue: false
        input name: "scheduledRefreshInterval", type: "enum", title: "Scheduled refresh interval", options: ["15": "15 minutes", "30": "30 minutes", "45": "45 minutes", "60": "60 minutes"], defaultValue: "15", required: true
        input name: "enablePowerReports", type: "bool", title: "Enable instantaneous power reporting", description: "OFF keeps switch-only diagnostic mode. ON subscribes to 0x0090/0x0008 power reports only; cumulative monitoring is removed.", defaultValue: false
        input name: "powerChangeThreshold", type: "enum", title: "Minimum power change to publish", options: ["0": "Every difference", "0.1": "0.1 W", "0.5": "0.5 W (recommended)", "1": "1 W", "2": "2 W", "5": "5 W"], defaultValue: "0.5", required: true
        input name: "matterReportMinSeconds", type: "enum", title: "Minimum Matter report interval", description: "Request a slower push-report cadence to reduce hub processing. Independent of scheduled refresh. The device controls actual reporting times.", options: ["30": "30 seconds (original behavior)", "60": "60 seconds (reduced load)", "120": "2 minutes (lower load)", "300": "5 minutes (lowest load)"], defaultValue: "30", required: true
        input name: "logEnable", type: "bool", title: "Enable debug logging", defaultValue: false
    }
}
private Integer onOffCluster() { 0x0006 }
private Integer powerCluster() { 0x0090 }
private Integer maxOutlets() { 6 }

// Avoid full discovery during routine preference changes.
void installed() {
    discover()
}

void updated() {
    if (logEnable) runIn(1800, "logsOff")
    // Retire any aggregate-batching jobs left by older releases.
    unschedule("flushAggregates")
    if (!(getChildDevices() ?: [])) {
        discover()
    } else {
        configure()
    }
}

void initialize() {
    configure()
}

void configure() {
    unschedule("flushAggregates")
    if (device.currentValue("driverVersion")?.toString() != "1.0.9") {
        sendEvent(name: "driverVersion", value: "1.0.9", displayed: false)
    }
    configureScheduledRefresh()
    subscribeToReports()
}

void logsOff() {
    device.updateSetting("logEnable", [value: "false", type: "bool"])
}

private Boolean isPowerEnabled() {
    // Fail closed on upgrade: do not inherit enableMeteringReports from older versions.
    // The device remains switch-only until power reporting is explicitly enabled.
    return settings.enablePowerReports in [true, "true"]
}

void discover() {
    if (device.currentValue("driverVersion")?.toString() != "1.0.9") {
        sendEvent(name: "driverVersion", value: "1.0.9", displayed: false)
    }
    List<Integer> eps = detectOutletEndpoints()
    if (!eps) eps = parseEndpointList(settings.endpointList)
    if (!eps) eps = (1..maxOutlets()).toList()
    eps = eps.unique().findAll { it > 0 }.take(maxOutlets()).sort()
    if (!eps) {
        log.warn "${device.displayName}: No outlet endpoints found."
        return
    }
    String configured = eps.join(",")
    if (settings.endpointList?.toString() != configured) {
        device.updateSetting("endpointList", [value: configured, type: "string"])
    }
    syncChildren(eps)
    // Parent aggregates must not trigger unnecessary events after driver upgrades.
    updateAggregateSwitch()
    if (isPowerEnabled()) {
        updateAggregatePower()
        updateAggregateVoltage()
        updateAggregateCurrent()
    }
    configure()
    // No automatic full-attribute read: the Matter subscription sends the initial snapshot.
}

// Old scheduled aggregate callbacks are harmless after upgrading from the GitHub 1.0.7 variant.
void flushAggregates() { }
private Boolean isScheduledRefreshEnabled() {
    return settings.enableScheduledRefresh in [true, "true"]
}
private Integer scheduledRefreshMinutes() {
    Integer minutes
    try {
        minutes = Integer.parseInt(settings.scheduledRefreshInterval?.toString() ?: "15")
    } catch (Exception ignored) {
        minutes = 15
    }
    return (minutes in [15, 30, 45, 60]) ? minutes : 15
}
private void configureScheduledRefresh() {
    // Remove any 5-minute recurring job created by earlier driver versions,
    // and cancel a pending one-shot job when settings change or are disabled.
    unschedule("refresh")
    unschedule("scheduledRefresh")
    if (!isScheduledRefreshEnabled() || !isPowerEnabled()) {
        if (logEnable) log.debug "Scheduled power refresh inactive."
        return
    }
    Integer minutes = scheduledRefreshMinutes()
    // A self-rescheduling one-shot job supports a true 45-minute cadence;
    // cron-style */45 minutes would cause a 15-minute gap each hour.
    runIn(minutes * 60, "scheduledRefresh", [overwrite: true])
    log.info "${device.displayName}: Scheduled power refresh enabled every ${minutes} minutes."
}
void scheduledRefresh() {
    // The guard ensures a queued job cannot refresh after the option is off.
    if (!isScheduledRefreshEnabled() || !isPowerEnabled()) return
    Integer minutes = scheduledRefreshMinutes()
    // Queue the next run before attempting the read, so a transient failure
    // does not permanently stop future scheduled refreshes.
    runIn(minutes * 60, "scheduledRefresh", [overwrite: true])
    refresh()
}
private List<Integer> detectOutletEndpoints() {
    def fps = matter.getMatterFingerprints()
    List<Integer> found = []
    fps?.each { fp ->
        String endpoint = "${fp.endpointId ?: ''}"
        Integer ep = parseEndpoint(endpoint)
        def advertised = fp.inClusters != null ? [fp.inClusters] : []
        boolean hasOnOff = advertised.any { clusterList ->
            def tokens = clusterList instanceof Collection ? clusterList : clusterList.toString().split(/[,;\s\[\]]+/).findAll { it }
            tokens.any { token ->
                if (token instanceof Number) return token.intValue() == onOffCluster()
                String t = token.toString().trim()
                Integer id = t.startsWith("0x") || t.length() == 4 ? parseMatterId(t) : parseEndpoint(t)
                id == onOffCluster()
            }
        }
        if (ep != null && ep > 0 && hasOnOff) found << ep
    }
    if (logEnable) log.debug "Fingerprint endpoint scan found ${found}"
    return found.unique().sort()
}
private List<Integer> detectMeterEndpoints() {
    def fps = matter.getMatterFingerprints()
    List<Integer> found = []
    fps?.each { fp ->
        Integer ep = parseEndpoint(fp.endpointId)
        def advertised = fp.inClusters != null ? [fp.inClusters] : []
        boolean hasElectrical = advertised.any { clusterList ->
            def tokens = clusterList instanceof Collection ? clusterList : clusterList.toString().split(/[,;\s\[\]]+/).findAll { it }
            tokens.any { token ->
                Integer id = parseClusterId(token)
                id == powerCluster()
            }
        }
        if (ep != null && ep > 0 && hasElectrical) found << ep
    }
    return found.unique().sort()
}
private Integer parseClusterId(def value) {
    if (value instanceof Number) return value.intValue()
    String s = value?.toString()?.trim()
    if (!s) return null
    if (s ==~ /(?i)0x[0-9a-f]+/) return Integer.parseInt(s.substring(2), 16)
    // Hubitat fingerprints use four-character hexadecimal Matter cluster IDs,
    // including values such as 0090 and 0091 that contain only digits.
    if (s ==~ /[0-9a-fA-F]{4}/) return Integer.parseInt(s, 16)
    if (s ==~ /[0-9]+/) return Integer.parseInt(s, 10)
    return parseMatterId(s)
}
private Integer meterEndpointFor(Integer outletEp, List<Integer> outletEps, List<Integer> meterEps) {
    meterEps = meterEps ?: []
    // The observed P316M reports both OnOff and electrical measurements on
    // endpoints 1-6. Prefer the same endpoint when the fingerprint confirms it.
    if (meterEps.contains(outletEp)) return outletEp
    // Accommodate firmware with separately advertised metering endpoints.
    if (meterEps.size() == outletEps.size()) {
        Integer index = outletEps.indexOf(outletEp)
        if (index >= 0) return meterEps[index]
    }
    // If fingerprint discovery is incomplete, use the observed P316M topology.
    return outletEp
}
private Integer parseEndpoint(def value) {
    if (value == null) return null
    String s = value.toString().trim()
    if (s ==~ /0x[0-9a-fA-F]+/) return Integer.parseInt(s.substring(2), 16)
    if (s ==~ /(?i)[0-9a-f]*[a-f][0-9a-f]*/) return Integer.parseInt(s, 16)
    if (s ==~ /[0-9]+/) return Integer.parseInt(s, 10)
    return null
}
private Integer parseMatterId(def value) {
    if (value == null) return null
    if (value instanceof Number) return value.intValue()
    String s = value.toString().trim()
    String hex = s.startsWith("0x") ? s.substring(2) : s
    if (!(hex ==~ /[0-9a-fA-F]+/)) return null
    return Integer.parseInt(hex, 16)
}

private List<Integer> parseEndpointList(def value) {
    if (!value) return []
    return value.toString().split(/[,;\s]+/).collect { parseEndpoint(it) }.findAll { it != null && it > 0 }
}
private void syncChildren(List<Integer> endpoints) {
    List<Integer> meterEps = detectMeterEndpoints()
    endpoints.eachWithIndex { Integer ep, Integer index ->
        String dni = "${device.deviceNetworkId}-outlet-${ep}"
        def child = getChildDevice(dni)
        if (!child) {
            log.info "${device.displayName}: Creating outlet ${ep}."
            child = addChildDevice("codex", "Tapo P316M Outlet", dni,
                [name: "${device.displayName} Outlet ${ep}", label: "${device.displayName} Outlet ${ep}", isComponent: true])
        }
        if (!child) {
            log.error "${device.displayName}: Could not create child for endpoint ${ep}."
            return
        }
        Integer meterEp = meterEndpointFor(ep, endpoints, meterEps)
        Map<String, String> desired = [endpoint: ep.toString(), outletNumber: (index + 1).toString(), meterEndpoint: meterEp.toString()]
        desired.each { key, val ->
            if (child.getDataValue(key) != val) child.updateDataValue(key, val)
        }
        // The child driver's own installed()/updated() sets its version.
        // Do not force a stale version event from the parent during discovery.
        if (logEnable) log.debug "Outlet ${ep}: switch and meter endpoint ${meterEp}"
    }
}
void on() { allOn() }
void off() { allOff() }

void allOn() { outletEndpoints().each { invokeOutlet(it, 0x01) } }
void allOff() { outletEndpoints().each { invokeOutlet(it, 0x00) } }
void onOutlet(def number) { withOutlet(number) { ep -> invokeOutlet(ep, 0x01) } }
void offOutlet(def number) { withOutlet(number) { ep -> invokeOutlet(ep, 0x00) } }
void toggleOutlet(def number) { withOutlet(number) { ep -> invokeOutlet(ep, 0x02) } }
void setOutletName(def number, String name) {
    Integer index = parseEndpoint(number)
    def child = childByOutletNumber(index)
    if (!child || !name?.trim()) return
    child.setLabel(name.trim())
}
private void withOutlet(def number, Closure action) {
    Integer n = parseEndpoint(number)
    List<Integer> eps = outletEndpoints()
    if (n == null || n < 1 || n > eps.size()) {
        log.warn "${device.displayName}: Outlet number must be between 1 and ${eps.size()}"
        return
    }
    action.call(eps[n - 1])
}

private def childByOutletNumber(Integer number) {
    getChildDevices().find { it.getDataValue("outletNumber") == number?.toString() }
}
private def childByMeterEndpoint(Integer endpoint) {
    if (endpoint == null) return null
    // This P316M reports switching and power on the same outlet endpoint.
    // Direct lookup avoids scanning all children on every power packet.
    def direct = getChildDevice("${device.deviceNetworkId}-outlet-${endpoint}")
    if (direct && (direct.getDataValue("meterEndpoint") in [null, "", endpoint.toString()])) return direct
    // Retain support for devices advertising a separate meter endpoint.
    def mapped = getChildDevices().find { it.getDataValue("meterEndpoint") == endpoint.toString() }
    return mapped ?: direct
}

private List<Integer> outletEndpoints() {
    List<Integer> eps = parseEndpointList(settings.endpointList)
    return eps ?: (1..maxOutlets()).toList()
}
private void invokeOutlet(Integer endpoint, Integer commandId) {
    String cmd = matter.invoke(endpoint, onOffCluster(), commandId)
    sendHubCommand(new hubitat.device.HubAction(cmd, hubitat.device.Protocol.MATTER))
    if (logEnable) log.debug "Outlet endpoint ${endpoint}: Matter OnOff command ${commandId}"
}
void refresh() {
    List paths = []
    List<Integer> outlets = outletEndpoints()
    List<Integer> meterEps = null
    outlets.each { Integer ep ->
        paths << matter.attributePath(ep, onOffCluster(), 0x0000)
        if (isPowerEnabled()) {
            def child = getChildDevice("${device.deviceNetworkId}-outlet-${ep}")
            Integer meterEp = parseEndpoint(child?.getDataValue("meterEndpoint"))
            if (meterEp == null) {
                if (meterEps == null) meterEps = detectMeterEndpoints()
                meterEp = meterEndpointFor(ep, outlets, meterEps)
            }
            paths << matter.attributePath(meterEp, powerCluster(), 0x0008)
            paths << matter.attributePath(meterEp, powerCluster(), 0x000B)
            paths << matter.attributePath(meterEp, powerCluster(), 0x000C)
        }
    }
    if (paths) sendHubCommand(new hubitat.device.HubAction(matter.readAttributes(paths), hubitat.device.Protocol.MATTER))
}
private void subscribeToReports() {
    String unsubscribeCommand = matter.unsubscribe()
    if (unsubscribeCommand) {
        sendHubCommand(new hubitat.device.HubAction(unsubscribeCommand, hubitat.device.Protocol.MATTER))
    }
    unschedule("establishSubscriptions")
    // Allow Matter to clear the old subscription before creating the next one.
    runIn(5, "establishSubscriptions", [overwrite: true])
}
private Integer matterReportMinInterval() {
    Integer seconds
    try {
        seconds = Integer.parseInt(settings.matterReportMinSeconds?.toString() ?: "30")
    } catch (Exception ignored) {
        seconds = 30
    }
    return (seconds in [30, 60, 120, 300]) ? seconds : 30
}
void establishSubscriptions() {
    List paths = [matter.attributePath(0xFFFF, onOffCluster(), 0x0000)]
    if (isPowerEnabled()) {
        paths << matter.attributePath(0xFFFF, powerCluster(), 0x0008)
    }
    Integer minSeconds = matterReportMinInterval()
    Integer maxSeconds = Math.max(300, minSeconds * 3)
    String cmd = matter.subscribe(minSeconds, maxSeconds, paths)
    if (cmd) sendHubCommand(new hubitat.device.HubAction(cmd, hubitat.device.Protocol.MATTER))
    if (logEnable) log.debug "Matter subscribed (${isPowerEnabled() ? 'switch + power' : 'switch only'}) ${minSeconds}-${maxSeconds}s."
}

void parse(String description) {
    // This is the hottest execution path. No persistent state writes or scheduled jobs.
    Map msg = matter.parseDescriptionAsMap(description)
    if (!msg) return
    Integer cluster = parseMatterId(msg.cluster)
    Integer attr = parseMatterId(msg.attrId ?: msg.attribute)
    if (cluster == null || attr == null) return
    boolean isSwitch = cluster == onOffCluster() && attr == 0x0000
    boolean isPower = cluster == powerCluster() && attr == 0x0008
    boolean isVoltage = cluster == powerCluster() && attr == 0x000B
    boolean isCurrent = cluster == powerCluster() && attr == 0x000C
    // Explicitly reject everything except OnOff and optional electrical power
    // measurements. Energy cluster 0x0091 is never decoded or published.
    if (!isSwitch && !(isPowerEnabled() && (isPower || isVoltage || isCurrent))) return
    Integer ep = parseEndpoint(msg.endpoint ?: msg.endpointId)
    if (ep == null || ep < 1) return
    def child = isSwitch ? getChildDevice("${device.deviceNetworkId}-outlet-${ep}") : childByMeterEndpoint(ep)
    if (!child) return
    def value = msg.value
    if (isSwitch) {
        Boolean onState = truthValue(value)
        if (onState != null) updateChildReading(child, "switch", onState ? "on" : "off", null)
    } else if (isPower) {
        BigDecimal raw = numericMatterValue(value)
        if (raw != null) updateChildReading(child, "power", (raw / 1000G).setScale(3, BigDecimal.ROUND_HALF_UP), "W")
    } else if (isVoltage) {
        BigDecimal raw = numericMatterValue(value)
        if (raw != null) updateChildReading(child, "voltage", (raw / 1000G).setScale(3, BigDecimal.ROUND_HALF_UP), "V")
    } else if (isCurrent) {
        BigDecimal raw = numericMatterValue(value)
        if (raw != null) updateChildReading(child, "amperage", (raw / 1000G).setScale(3, BigDecimal.ROUND_HALF_UP), "A")
    }
}

private BigDecimal configuredThreshold(String key, String fallback) {
    try { return new BigDecimal(settings[key]?.toString() ?: fallback) }
    catch (Exception ignored) { return new BigDecimal(fallback) }
}

private Boolean shouldPublish(def oldValue, def value, String attribute) {
    if (oldValue == null) return true
    if (attribute == "switch") return oldValue.toString() != value.toString()
    BigDecimal current
    BigDecimal previous
    try {
        current = new BigDecimal(value.toString())
        previous = new BigDecimal(oldValue.toString())
    } catch (Exception ignored) {
        return oldValue.toString() != value.toString()
    }
    if (current.compareTo(previous) == 0) return false
    // Never hide transitions to/from zero power or current.
    if (attribute in ["power", "amperage"] && ((current == 0G) != (previous == 0G))) return true
    BigDecimal threshold = attribute == "power" ? configuredThreshold("powerChangeThreshold", "0.5") :
        (attribute == "voltage" ? 0.5G : 0.01G)
    return (current - previous).abs() >= threshold
}

private void updateChildReading(def child, String attribute, def value, String units) {
    // Stop before child.parse/sendEvent unless a material change occurred.
    if (!shouldPublish(child.currentValue(attribute), value, attribute)) return
    Map event = [name: attribute, value: value]
    if (units != null) event.unit = units
    child.parse([event])
    switch (attribute) {
        case "switch": updateAggregateSwitch(child, value); break
        case "power": updateAggregatePower(child, value); break
        case "voltage": updateAggregateVoltage(child, value); break
        case "amperage": updateAggregateCurrent(child, value); break
    }
}

private Boolean sameReading(def oldValue, def newValue) {
    if (oldValue == null) return false
    if (newValue instanceof Number) {
        try { return new BigDecimal(oldValue.toString()).compareTo(new BigDecimal(newValue.toString())) == 0 }
        catch (Exception ignored) { return false }
    }
    return oldValue.toString() == newValue.toString()
}
private Boolean truthValue(def value) {
    if (value instanceof Boolean) return value
    if (value instanceof Number) return value.intValue() != 0
    if (value == null) return null
    String v = value.toString().trim().toLowerCase()
    if (v in ["true", "on", "1", "01"]) return true
    if (v in ["false", "off", "0", "00"]) return false
    if (!(v ==~ /[0-9a-f]+/)) return null
    return Integer.parseInt(v, 16) != 0
}
private BigDecimal numericMatterValue(def value) {
    if (value instanceof Number) return new BigDecimal(value.toString())
    if (value instanceof Map) {
        def candidate = value.value ?: value.rawValue ?: value[0] ?: value["0"]
        if (candidate != null) return numericMatterValue(candidate)
    }
    if (value instanceof List && value.size() == 1) return numericMatterValue(value[0])
    if (value == null) return null
    String s = value.toString().trim()
    String hex = s.startsWith("0x") || s.startsWith("0X") ? s.substring(2) : s
    hex = hex.replaceAll(/[^0-9a-fA-F]/, "")
    if (!hex || hex.length() % 2 != 0) return null
    // Matter reports are hexadecimal strings even when every character is a decimal digit.
    return new BigInteger(hex, 16) as BigDecimal
}
private void publishAggregate(String attribute, def value, String unit = null) {
    if (value == null || sameReading(device.currentValue(attribute), value)) return
    Map event = [name: attribute, value: value]
    if (unit != null) event.unit = unit
    sendEvent(event)
}
// Substitute the new value for the changed child. Hubitat child sendEvent()
// need not be reflected by currentValue() synchronously in the same parse call.
private List aggregateInputs(String attribute, def changedChild = null, def changedValue = null) {
    String changedDni = changedChild?.deviceNetworkId
    return getChildDevices().collect { ch ->
        (changedDni && ch.deviceNetworkId == changedDni) ? changedValue : ch.currentValue(attribute)
    }.findAll { it != null }
}
private void updateAggregateSwitch(def child = null, def value = null) {
    List vals = aggregateInputs("switch", child, value).findAll { it in ["on", "off"] }
    if (vals) publishAggregate("switch", vals.contains("on") ? "on" : "off")
}
private void updateAggregatePower(def child = null, def value = null) {
    List vals = aggregateInputs("power", child, value)
    if (vals) publishAggregate("power", vals.collect { it as BigDecimal }.sum().setScale(3, BigDecimal.ROUND_HALF_UP), "W")
}
private void updateAggregateVoltage(def child = null, def value = null) {
    List vals = aggregateInputs("voltage", child, value)
    if (vals) publishAggregate("voltage", (vals.collect { it as BigDecimal }.sum() / vals.size()).setScale(3, BigDecimal.ROUND_HALF_UP), "V")
}
private void updateAggregateCurrent(def child = null, def value = null) {
    List vals = aggregateInputs("amperage", child, value)
    if (vals) publishAggregate("amperage", vals.collect { it as BigDecimal }.sum().setScale(3, BigDecimal.ROUND_HALF_UP), "A")
}
void componentOn(def child) { Integer ep = parseEndpoint(child.getDataValue("endpoint")); if (ep != null) invokeOutlet(ep, 0x01) }
void componentOff(def child) { Integer ep = parseEndpoint(child.getDataValue("endpoint")); if (ep != null) invokeOutlet(ep, 0x00) }
void componentRefresh(def child) { Integer ep = parseEndpoint(child.getDataValue("endpoint")); if (ep != null) readEndpoint(ep) }
void componentInitialize(def child) { /* Subscription provides initial values; no automatic refresh storm. */ }
private void readEndpoint(Integer ep) {
    List paths = [matter.attributePath(ep, onOffCluster(), 0x0000)]
    if (isPowerEnabled()) {
        def child = getChildDevice("${device.deviceNetworkId}-outlet-${ep}")
        Integer meterEp = parseEndpoint(child?.getDataValue("meterEndpoint")) ?: ep
        paths << matter.attributePath(meterEp, powerCluster(), 0x0008)
        paths << matter.attributePath(meterEp, powerCluster(), 0x000B)
        paths << matter.attributePath(meterEp, powerCluster(), 0x000C)
    }
    sendHubCommand(new hubitat.device.HubAction(matter.readAttributes(paths), hubitat.device.Protocol.MATTER))
}
