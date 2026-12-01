# Tema 04 – Tracker personal de autobuz (CTP Cluj + ESP32-C3)

- **Student:** `andreea-bidian`
- **Dispozitiv ESP32-C3:** `esp32-c897b8`

## 1. Arhitectura sistemului

Aplicația monitorizează în timp real poziția autobuzelor CTP Cluj pentru o linie, un sens și o stație alese de utilizator, calculează distanța (formula Haversine) până la stație și semnalizează vizual apropierea pe placa ESP32-C3 prin LED-ul albastru. Utilizatorul poate confirma urcarea în autobuz apăsând butonul fizic `BOOT`.

    +-----------------------+        REST (/api/lines, /api/line)       +-------------------------+
    |   Server CTP Cluj     | ----------------------------------------> |                         |
    | control.aut.utcluj.ro |                                           |     Aplicația Java      |
    |  (REST + RabbitMQ)    | --- RabbitMQ (fanout: cluj.vehicles) ---> |     (BusTrackerApp)     |
    +-----------------------+       coadă temporară proprie             +-------------------------+
                                                                           |                 ^
                                                  MQTT: .../commands       |                 | MQTT: .../events
                                              (UPDATE;<Z>;<D>;<L> / RESET) |                 | (BOARDED / RESUME)
                                                                           v                 |
                                                                        +-------------------------+
                                                                        |     Placa ESP32-C3      |
                                                                        |   LED albastru (GPIO 8) |
                                                                        |   Buton BOOT (GPIO 9)   |
                                                                        +-------------------------+

## 2. Protocolul MQTT

Broker: `control.aut.utcluj.ro:11188`

| Directie      |                     | Topic |                                        | Format mesaj |                           | Rol |

| Java -> ESP32 | `ssatr/andreea-bidian/devices/esp32-c897b8/commands` | `UPDATE;<ZONE>;<DIST_M>;<LINE>`       | Actualizează zona de proximitate și distanța |
| Java -> ESP32 | `ssatr/andreea-bidian/devices/esp32-c897b8/commands` | `RESET`                               | Resetează starea plăcii la `NONE` (LED stins) |
| ESP32 -> Java | `ssatr/andreea-bidian/devices/esp32-c897b8/events`   | `<deviceId>;<epochMs>;BOARDED;<line>` | Confirmă urcarea în autobuz (pune urmărirea pe pauză) |
| ESP32 -> Java | `ssatr/andreea-bidian/devices/esp32-c897b8/events`   | `<deviceId>;<epochMs>;RESUME;<line>`  | Reia urmărirea autobuzului de pe placă |

## 3. Semnalizare LED și butonul BOOT

| Zonă          |    Conditie                         | Comportament LED albastru (GPIO 8, activ LOW) |

| `NONE`        | Niciun vehicul activ / timeout 90 s | Stins |
| `FAR`         | Distanță > 1500 m                   | Clipire lentă (200 ms ON / 1800 ms OFF) |
| `APPROACHING` | Distanță între 400 m și 1500 m      | Clipire medie (400 ms ON / 400 ms OFF) |
| `NEAR`        | Distanță <= 400 m                   | Clipire rapidă (100 ms ON / 100 ms OFF) |
| `BOARDED`     | Apăsare buton `BOOT`                | Aprins continuu (a doua apăsare revine la `RESUME`) |

## 4. Taskurile FreeRTOS pe ESP32-C3

Starea comună (`TrackerState`) este protejată prin mutex (`stateMutex`), iar comunicarea din ISR și callback-ul MQTT se face neblocant prin cozi (`buttonQueue`, `commandQueue`):

| Task |               |Tip |        |Perioadă / Declanșare |        |Prioritate |                             |Responsabilitate |

| `ledControlTask` | Periodic | `T = 100 ms` (`xTaskDelayUntil`)     | 4 | Comandă LED-ul conform zonei curente și verifică timeout-ul de 90 s |
| `buttonTask`     | Sporadic | `T_min = 1000 ms` (din `button_isr`) | 3 | Filtrează bounce-ul butonului `BOOT` și publică `BOARDED` / `RESUME` |
| `commandTask`    | Aperiodic| La mesaj pe `commandQueue`           | 2 | Parsează comenzile MQTT `UPDATE` și `RESET` și actualizează starea |


## 5. Configurare și rulare

### ESP32-C3 (Arduino IDE)
1. Deschide `esp32_tracker/esp32_tracker.ino`.
2. Configurează datele Wi-Fi (2.4 GHz) în `config.h` (pentru laborator: `iot-demo` / `demo123!`).
3. Selectează placa **ESP32C3 Dev Module**, **USB CDC On Boot: Enabled**, portul serial și apasă **Upload**.

### Aplicația Java (IntelliJ IDEA sau Maven)
1. Copiază `aplicatie-java/.env.example` în `aplicatie-java/.env` și completează `CTP_API_KEY`, `RABBIT_USER` și `RABBIT_PASS`.
2. Rulează `BusTrackerApp.main()` din IntelliJ IDEA sau din linia de comandă:

    cd aplicatie-java
    mvn -q compile exec:java

3. Introdu numărul liniei (ex. `24B`, `35`, `6`), alege sensul și stația dorită.