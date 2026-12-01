#pragma once

#include <Arduino.h>

// Rețeaua Wi-Fi (ESP32-C3 funcționează doar pe 2.4 GHz).
// Înainte de git push, lăsați valorile pentru laborator ("iot-demo").
const char* const WIFI_SSID = "Digi137";
const char* const WIFI_PASSWORD = "andreea1";

const char* const BROKER_URI = "mqtt://control.aut.utcluj.ro:11188";
const char* const NTP_SERVER = "pool.ntp.org";

const char* const STUDENT = "andreea-bidian";

// ID-ul dispozitivului, citit automat din adresa MAC (connection.cpp)
extern const char* const DEVICE_ID;

// Pinii plăcii ESP32-C3 Super Mini
const int BUTTON_PIN = 9;  // butonul BOOT: LOW când este apăsat (INPUT_PULLUP)
const int LED_PIN = 8;     // LED-ul albastru de pe placă: aprins pe LOW

// Parametrii de timp ai taskurilor FreeRTOS
const uint32_t LED_PERIOD_MS = 100;         // task periodic LED (100 ms)
const uint32_t MIN_INTERARRIVAL_MS = 1000;  // task sporadic buton (minim 1 s)
const uint32_t STALE_TIMEOUT_MS = 90000;    // 90 s fără actualizare => stinge LED-ul

// Topic-uri MQTT: ssatr/<STUDENT>/devices/<DEVICE_ID>/<kind>
//   "commands" : Java -> ESP32 ("UPDATE;<ZONE>;<DIST_M>;<LINE>" sau "RESET")
//   "events"   : ESP32 -> Java ("deviceId;timestamp;BOARDED;line" sau "...;RESUME;line")
inline void make_topic(char* buf, size_t size, const char* kind) {
    snprintf(buf, size, "ssatr/%s/devices/%s/%s", STUDENT, DEVICE_ID, kind);
}