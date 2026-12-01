#include "config.h"
#include "connection.h"

// Stările de proximitate afișate pe LED
enum TrackerZone {
    ZONE_NONE,         // niciun autobuz / inactiv -> LED stins
    ZONE_FAR,          // > 1500 m                 -> clipire lentă (o dată la 2 s)
    ZONE_APPROACHING,  // 400 - 1500 m             -> clipire medie (400 ms ON / 400 ms OFF)
    ZONE_NEAR,         // <= 400 m                 -> clipire rapidă (100 ms ON / 100 ms OFF)
    ZONE_BOARDED       // confirmat din BOOT       -> LED aprins continuu
};

const char* const ZONE_NAMES[] = {"NONE", "FAR", "APPROACHING", "NEAR", "BOARDED"};

// Stare partajată între cele 3 taskuri (protejată de stateMutex)
struct TrackerState {
    TrackerZone zone;
    int32_t distance_m;
    char line[16];
    uint32_t last_update_ms;
};

TrackerState state = {ZONE_NONE, -1, "", 0};
SemaphoreHandle_t stateMutex = nullptr;

// Evenimente pentru cozi (transmise prin valoare)
struct ButtonEvent {
    TickType_t timestamp_ticks;
};

struct CommandEvent {
    char text[COMMAND_MAX_LEN];
};

QueueHandle_t buttonQueue = nullptr;
QueueHandle_t commandQueue = nullptr;

static TrackerZone parse_zone(const char* name) {
    if (strcmp(name, "FAR") == 0) return ZONE_FAR;
    if (strcmp(name, "APPROACHING") == 0) return ZONE_APPROACHING;
    if (strcmp(name, "NEAR") == 0) return ZONE_NEAR;
    return ZONE_NONE;
}

// ============================================================================
// ISR buton BOOT (scurtă, în IRAM, fără mutex, doar pune timestamp-ul în coadă)
// ============================================================================
void IRAM_ATTR button_isr(void) {
    ButtonEvent ev;
    ev.timestamp_ticks = xTaskGetTickCountFromISR();
    BaseType_t woken = pdFALSE;
    xQueueSendFromISR(buttonQueue, &ev, &woken);
    portYIELD_FROM_ISR(woken);
}

// ============================================================================
// Callback MQTT (rulează pe taskul MQTT: doar copiază comanda neblocant)
// ============================================================================
void command_received(const char* text) {
    if (commandQueue == nullptr) return;
    CommandEvent ev;
    snprintf(ev.text, COMMAND_MAX_LEN, "%s", text);
    xQueueSend(commandQueue, &ev, 0);
}

// ============================================================================
// Task 1 – Periodic LED (T = 100 ms, prioritate 4 – Rate Monotonic)
// ============================================================================
void ledControlTask(void* param) {
    TickType_t lastWake = xTaskGetTickCount();
    uint32_t tick = 0;

    for (;;) {
        TrackerZone currentZone;

        xSemaphoreTake(stateMutex, portMAX_DELAY);
        // Watchdog: dacă nu mai vin date de la aplicația Java timp de 90 s, revenim la NONE
        if (state.zone != ZONE_NONE && state.zone != ZONE_BOARDED &&
            (millis() - state.last_update_ms) > STALE_TIMEOUT_MS) {
            state.zone = ZONE_NONE;
            state.distance_m = -1;
        }
        currentZone = state.zone;
        xSemaphoreGive(stateMutex);

        bool ledOn = false;
        switch (currentZone) {
            case ZONE_NONE:
                ledOn = false;
                break;
            case ZONE_FAR:
                ledOn = (tick % 20) < 2;   // 200 ms ON, 1800 ms OFF
                break;
            case ZONE_APPROACHING:
                ledOn = (tick % 8) < 4;    // 400 ms ON, 400 ms OFF
                break;
            case ZONE_NEAR:
                ledOn = (tick % 2) == 0;   // 100 ms ON, 100 ms OFF (urgent)
                break;
            case ZONE_BOARDED:
                ledOn = true;              // aprins continuu
                break;
        }

        // LED-ul albastru de pe ESP32-C3 Super Mini este activ pe LOW
        digitalWrite(LED_PIN, ledOn ? LOW : HIGH);
        tick++;

        xTaskDelayUntil(&lastWake, pdMS_TO_TICKS(LED_PERIOD_MS));
    }
}

// ============================================================================
// Task 2 – Sporadic buton BOOT (T_min = 1000 ms, prioritate 3)
// Filtrează bounce-ul și trimite confirmarea BOARDED / RESUME către Java
// ============================================================================
void buttonTask(void* param) {
    ButtonEvent ev;
    bool hasAccepted = false;
    TickType_t lastAccepted = 0;

    for (;;) {
        if (xQueueReceive(buttonQueue, &ev, portMAX_DELAY) == pdTRUE) {
            if (hasAccepted && (ev.timestamp_ticks - lastAccepted) < pdMS_TO_TICKS(MIN_INTERARRIVAL_MS)) {
                Serial.println("[sporadic] Apăsare BOOT respinsă (bounce / prea repede).");
                continue;
            }
            hasAccepted = true;
            lastAccepted = ev.timestamp_ticks;

            bool nowBoarded;
            char lineCopy[16];

            xSemaphoreTake(stateMutex, portMAX_DELAY);
            if (state.zone != ZONE_BOARDED) {
                state.zone = ZONE_BOARDED;
                nowBoarded = true;
            } else {
                state.zone = ZONE_NONE;
                nowBoarded = false;
            }
            snprintf(lineCopy, sizeof(lineCopy), "%s", state.line[0] ? state.line : "-");
            xSemaphoreGive(stateMutex);

            char payload[96];
            snprintf(payload, sizeof(payload), "%s;%lld;%s;%s",
                     DEVICE_ID,
                     (long long)epoch_ms(),
                     nowBoarded ? "BOARDED" : "RESUME",
                     lineCopy);
            mqtt_publish("events", payload);

            Serial.printf("[sporadic] Trimis pe MQTT (events): %s\n", payload);
        }
    }
}

// ============================================================================
// Task 3 – Aperiodic comenzi MQTT (prioritate 2)
// Procesează mesajele UPDATE;<ZONE>;<DIST>;<LINE> și RESET primite din Java
// ============================================================================
void commandTask(void* param) {
    CommandEvent cmd;

    for (;;) {
        if (xQueueReceive(commandQueue, &cmd, portMAX_DELAY) == pdTRUE) {
            if (strcmp(cmd.text, "RESET") == 0) {
                xSemaphoreTake(stateMutex, portMAX_DELAY);
                state.zone = ZONE_NONE;
                state.distance_m = -1;
                state.line[0] = '\0';
                state.last_update_ms = millis();
                xSemaphoreGive(stateMutex);
                Serial.println("[aperiodic] RESET primit -> stare resetată la NONE.");
                continue;
            }

            if (strncmp(cmd.text, "UPDATE;", 7) == 0) {
                char zoneBuf[20] = "";
                int dist = -1;
                char lineBuf[16] = "";
                int parsed = sscanf(cmd.text + 7, "%19[^;];%d;%15s", zoneBuf, &dist, lineBuf);
                if (parsed >= 2) {
                    TrackerZone newZone = parse_zone(zoneBuf);
                    bool ignoredBecauseBoarded = false;

                    xSemaphoreTake(stateMutex, portMAX_DELAY);
                    if (state.zone == ZONE_BOARDED) {
                        ignoredBecauseBoarded = true;
                    } else {
                        state.zone = newZone;
                        state.distance_m = dist;
                        snprintf(state.line, sizeof(state.line), "%s", parsed == 3 ? lineBuf : "-");
                        state.last_update_ms = millis();
                    }
                    xSemaphoreGive(stateMutex);

                    if (!ignoredBecauseBoarded) {
                        Serial.printf("[aperiodic] Linia %s -> zonă=%s, distanță=%d m\n",
                                      lineBuf, ZONE_NAMES[newZone], dist);
                    }
                }
            }
        }
    }
}

void setup() {
    Serial.begin(115200);
    Serial.setTxTimeoutMs(0);

    uint32_t t = millis();
    while (!Serial && millis() - t < 3000) delay(10);
    delay(200);
    Serial.println();
    Serial.printf("=== tema 04: STUDENT %s, DEVICE_ID %s ===\n", STUDENT, DEVICE_ID);

    pinMode(LED_PIN, OUTPUT);
    digitalWrite(LED_PIN, HIGH);  // LED stins inițial
    pinMode(BUTTON_PIN, INPUT_PULLUP);

    wifi_connect();
    time_sync();

    // Creăm mutexul și cozile ÎNAINTE de mqtt_start()
    stateMutex = xSemaphoreCreateMutex();
    buttonQueue = xQueueCreate(16, sizeof(ButtonEvent));
    commandQueue = xQueueCreate(8, sizeof(CommandEvent));

    mqtt_start();

    // Priorități între 2 și 19 (peste loopTask=1, sub taskurile Wi-Fi 20-23)
    xTaskCreate(ledControlTask, "led_ctrl", 4096, nullptr, 4, nullptr);
    xTaskCreate(buttonTask,     "btn_spor", 4096, nullptr, 3, nullptr);
    xTaskCreate(commandTask,    "cmd_aper", 4096, nullptr, 2, nullptr);

    attachInterrupt(digitalPinToInterrupt(BUTTON_PIN), button_isr, FALLING);
}

void loop() {
    delay(1000);
}