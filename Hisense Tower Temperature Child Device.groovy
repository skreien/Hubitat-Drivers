// Tapo P316M Outlet - child driver v1.0.1 (energy monitoring removed)
metadata {
    definition(name: "Tapo P316M Outlet", namespace: "codex", author: "OpenAI", component: true) {
        attribute "driverVersion", "string"
        capability "Switch"
        capability "Power Meter"
        capability "Voltage Measurement"
        capability "CurrentMeter"
        capability "Refresh"
        capability "Initialize"
    }
}

void installed() { updateDriverVersion() }
void updated() { updateDriverVersion() }
void on() { parent?.componentOn(this.device) }
void off() { parent?.componentOff(this.device) }
void refresh() { parent?.componentRefresh(this.device) }
void initialize() {
    updateDriverVersion()
    parent?.componentInitialize(this.device)
}
private void updateDriverVersion() {
    if (device.currentValue("driverVersion")?.toString() != "1.0.1") {
        sendEvent(name: "driverVersion", value: "1.0.1", displayed: false)
    }
}
void parse(List<Map> events) {
    events.each { Map evt ->
        if (evt?.name in ["switch", "power", "voltage", "amperage"]) {
            sendEvent(evt)
        }
    }
}
