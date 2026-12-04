/*
 * =====================================================================
 *  MIKROSKOP KAMERA HP — FIRMWARE ARDUINO NANO V3 (ATmega328P) v1.2
 *  Driver : 2x Mini L298N (MX1508) untuk Motor Stepper Zoom & Fokus
 *  Koneksi: USB OTG Serial 115200 baud <-> Aplikasi Android MikroskopCam
 *  Status : Tanpa library tambahan — 100% siap ArduinoDroid / Termux / IDE
 * =====================================================================
 *
 *  JALUR PIN ARDUINO NANO V3:
 *    - D2, D3, D4, D5  -> INT1, INT2, INT3, INT4 Mini L298N #1 (ZOOM)
 *    - D6, D7, D8, D9  -> INT1, INT2, INT3, INT4 Mini L298N #2 (FOKUS)
 *    - GND             -> (-) Charger 5V 2A & (-) kedua Mini L298N
 *    - A0 (opsional)   -> Pembagi tegangan 2x 10k Ohm dari (+) motor
 *                         (Otomatis terdeteksi V:-- jika A0 dibiarkan kosong)
 *
 *  PROTOKOL SERIAL (115200 baud, diakhiri Newline '\n'):
 *    Z:<step>   -> Gerak ZOOM relatif (contoh Z:25 atau Z:-25)
 *    F:<step>   -> Gerak FOKUS relatif (contoh F:10 atau F:-10)
 *    SZ:<1-100> -> Kecepatan ZOOM dalam batas aman
 *    SF:<1-100> -> Kecepatan FOKUS dalam batas aman
 *    M:<0|1|2>  -> Mode: 0=Hemat (Wave), 1=Halus (Half-Step), 2=Kuat (Full)
 *    IZ:<0|1>   -> Balik arah ZOOM
 *    IF:<0|1>   -> Balik arah FOKUS
 *    RZ / RF    -> Reset posisi hitung ZOOM / FOKUS ke 0
 *    S / STOP   -> Hentikan semua motor seketika & matikan arus (0 mA)
 *    STAT       -> Kirim laporan telemetri sekarang
 *    PING       -> Balas PONG
 * =====================================================================
 */

#include <Arduino.h>
#include <EEPROM.h>

// ==================== KONFIGURASI PIN ====================
const uint8_t ZOOM_PINS[4]  = {2, 3, 4, 5}; // Mini L298N #1 (ZOOM)
const uint8_t FOKUS_PINS[4] = {6, 7, 8, 9}; // Mini L298N #2 (FOKUS)
const uint8_t VOLT_PIN      = A0;           // Opsional: pembagi 2x 10k Ohm
const uint8_t POT_ZOOM_PIN  = A1;           // Opsional: Kaki Tengah Potensio 1 (ZOOM)
const uint8_t POT_FOKUS_PIN = A2;           // Opsional: Kaki Tengah Potensio 2 (FOKUS)

// Konfigurasi Potensio Analog Halus (Sensitivitas ikut Slider Speed Zoom & Fokus yang tersimpan di EEPROM!)
const int  POT_DEADBAND_ADC           = 6;     // Anti-getar saat tangan lepas dari potensio bekas
const int  POT_WAKE_THRESHOLD_ADC     = 18;    // Baru aktif setelah potensio benar-benar diputar jari
const unsigned long POT_SAMPLE_MS     = 22UL;
const uint8_t EEPROM_MAGIC            = 0xA7;

// ==================== BATAS AMAN MOTOR (ANTI KEBAKAR) ====================
// Dikalibrasi khusus stepper mini handycam (Half-Step) & sinkron dgn Contrast AF aplikasi:
// - Speed 1%   = 9500 us/step (~105 half-step/detik, ekstra halus)
// - Speed 45%  = ~5800 us/step (24 step AF selesai ~139 ms < 175 ms window kamera!)
// - Speed 100% = 1400 us/step (~715 half-step/detik, batas cepat aman anti-stall)
const unsigned long MIN_STEP_DELAY_US = 1400UL;
const unsigned long MAX_STEP_DELAY_US = 9500UL;

// Otomatis putus arus ke motor (LOW semua = 0 mA) setelah diam 100 ms:
const unsigned long IDLE_OFF_MS       = 100UL;

// Proteksi jalan terus-menerus satu arah > 8 detik (anti mentok / tombol nyangkut):
const unsigned long MAX_CONT_RUN_MS   = 8000UL;

// Batas antrian langkah tertunda agar responsif (tidak jalan sendiri setelah jari lepas):
const long MAX_PENDING_STEPS          = 1200L;

// Kalibrasi pembagi tegangan A0 (2x resistor sama besar = faktor 2.0)
const float VOLT_DIVIDER_RATIO        = 2.0f;
const float ADC_REF_VOLT              = 5.0f;

// Interval kirim status ke HUD transparan aplikasi (ms)
const unsigned long TELEMETRY_MS      = 450UL;

// ==================== POLA STEPPER BIPOLAR ====================
// Mode 0: Wave Drive (1 koil aktif bergantian — paling hemat arus & paling dingin)
const uint8_t SEQ_WAVE[4][4] = {
  {1, 0, 0, 0},
  {0, 0, 1, 0},
  {0, 1, 0, 0},
  {0, 0, 0, 1}
};

// Mode 1: Half-Step 8-fase (paling halus & minim getaran untuk mikroskop — DEFAULT)
const uint8_t SEQ_HALF[8][4] = {
  {1, 0, 0, 0},
  {1, 0, 1, 0},
  {0, 0, 1, 0},
  {0, 1, 1, 0},
  {0, 1, 0, 0},
  {0, 1, 0, 1},
  {0, 0, 0, 1},
  {1, 0, 0, 1}
};

// Mode 2: Full-Step 2-koil (torsi paling kuat bila mekanik lensa agak berat)
const uint8_t SEQ_FULL[4][4] = {
  {1, 0, 1, 0},
  {0, 1, 1, 0},
  {0, 1, 0, 1},
  {1, 0, 0, 1}
};

// ==================== STRUKTUR DATA MOTOR ====================
struct StepperMotor {
  const uint8_t* pins;
  long currentPos;
  long targetPos;
  int8_t seqIndex;
  int8_t lastRunDir;
  uint8_t speedPct;
  unsigned long stepDelayUs;
  unsigned long lastStepUs;
  unsigned long lastActiveMs;
  unsigned long runStartMs;
  bool energized;
  bool running;
  bool invertDir;
};

StepperMotor motorZoom  = {ZOOM_PINS,  0, 0, 0, 0, 45, 5800UL, 0, 0, 0, false, false, false};
StepperMotor motorFokus = {FOKUS_PINS, 0, 0, 0, 0, 28, 7200UL, 0, 0, 0, false, false, false};

uint8_t driveMode = 1; // Default: 1 (Half-Step halus)
unsigned long lastTelemetryMs = 0;
unsigned long lastPotSampleMs = 0;
bool eepromDirty = false;
unsigned long eepromDirtyMs = 0;

struct PotControl {
  uint8_t pin;
  bool initialized;
  bool awake;
  int bootAdc;
  int filteredAdc;
  int anchorAdc;
};

PotControl potZoom  = {POT_ZOOM_PIN,  false, false, 1023, 1023, 1023};
PotControl potFokus = {POT_FOKUS_PIN, false, false, 1023, 1023, 1023};

char cmdBuf[48];
uint8_t cmdLen = 0;

// ==================== FUNGSI KONTROL MOTOR ====================
unsigned long speedPctToDelayUs(uint8_t pct) {
  if (pct < 1) pct = 1;
  if (pct > 100) pct = 100;
  return MAX_STEP_DELAY_US - ((unsigned long)(pct - 1) * (MAX_STEP_DELAY_US - MIN_STEP_DELAY_US)) / 99UL;
}

void releaseMotor(StepperMotor &m) {
  for (uint8_t i = 0; i < 4; i++) {
    digitalWrite(m.pins[i], LOW);
  }
  m.energized = false;
  m.running = false;
  m.lastRunDir = 0;
}

void applyStepPattern(StepperMotor &m) {
  const uint8_t* pat;
  if (driveMode == 0) {
    pat = SEQ_WAVE[m.seqIndex & 0x03];
  } else if (driveMode == 2) {
    pat = SEQ_FULL[m.seqIndex & 0x03];
  } else {
    pat = SEQ_HALF[m.seqIndex & 0x07];
  }
  for (uint8_t i = 0; i < 4; i++) {
    digitalWrite(m.pins[i], pat[i] ? HIGH : LOW);
  }
  m.energized = true;
}

void queueSteps(StepperMotor &m, long deltaSteps) {
  if (deltaSteps == 0) return;
  if (deltaSteps > MAX_PENDING_STEPS)  deltaSteps = MAX_PENDING_STEPS;
  if (deltaSteps < -MAX_PENDING_STEPS) deltaSteps = -MAX_PENDING_STEPS;

  int8_t cmdDir = (deltaSteps > 0) ? 1 : -1;
  if (!m.running || cmdDir != m.lastRunDir) {
    m.runStartMs = millis();
    m.lastRunDir = cmdDir;
  }

  // Akumulasi langkah akurat (mendukung Bar Volume USB, Tap +/-, dan Contrast AF)
  long newTarget = m.targetPos + deltaSteps;
  long pending = newTarget - m.currentPos;
  if (pending > MAX_PENDING_STEPS)  newTarget = m.currentPos + MAX_PENDING_STEPS;
  if (pending < -MAX_PENDING_STEPS) newTarget = m.currentPos - MAX_PENDING_STEPS;

  m.targetPos = newTarget;
  m.running = (m.targetPos != m.currentPos);
}

void updateMotor(StepperMotor &m) {
  unsigned long nowUs = micros();
  unsigned long nowMs = millis();

  if (m.currentPos != m.targetPos) {
    // Proteksi anti-nyangkut satu arah > 8 detik
    if (m.running && (nowMs - m.runStartMs >= MAX_CONT_RUN_MS)) {
      m.targetPos = m.currentPos;
      releaseMotor(m);
      Serial.println(F("WARN:TIMEOUT_STOP"));
      return;
    }

    if ((nowUs - m.lastStepUs) >= m.stepDelayUs) {
      m.lastStepUs = nowUs;
      m.lastActiveMs = nowMs;

      int8_t dir = (m.targetPos > m.currentPos) ? 1 : -1;
      m.currentPos += dir;

      int8_t physDir = m.invertDir ? -dir : dir;
      uint8_t mod = (driveMode == 1) ? 8 : 4;
      m.seqIndex = (m.seqIndex + physDir + mod) % mod;

      applyStepPattern(m);
    }
  } else {
    m.running = false;
    // Auto-Off: putus arus kumparan ke 0 mA begitu selesai bergerak
    if (m.energized && (nowMs - m.lastActiveMs >= IDLE_OFF_MS)) {
      releaseMotor(m);
    }
  }
}

void stopAllMotors() {
  motorZoom.targetPos = motorZoom.currentPos;
  motorFokus.targetPos = motorFokus.currentPos;
  releaseMotor(motorZoom);
  releaseMotor(motorFokus);
}

// ==================== SIMPAN & BACA SETELAN SIDEBAR DI EEPROM PERMANEN ====================
void markSettingsDirty() {
  eepromDirty = true;
  eepromDirtyMs = millis();
}

void flushSettingsToEepromIfDue() {
  if (!eepromDirty) return;
  if (millis() - eepromDirtyMs < 700UL) return;
  eepromDirty = false;
  EEPROM.update(0, EEPROM_MAGIC);
  EEPROM.update(1, motorZoom.speedPct);
  EEPROM.update(2, motorFokus.speedPct);
  EEPROM.update(3, driveMode);
  EEPROM.update(4, motorZoom.invertDir ? 1 : 0);
  EEPROM.update(5, motorFokus.invertDir ? 1 : 0);
}

void loadSettingsFromEeprom() {
  if (EEPROM.read(0) != EEPROM_MAGIC) return;
  uint8_t sz = EEPROM.read(1);
  uint8_t sf = EEPROM.read(2);
  uint8_t dm = EEPROM.read(3);
  uint8_t iz = EEPROM.read(4);
  uint8_t inf = EEPROM.read(5);
  if (sz >= 1 && sz <= 100) motorZoom.speedPct = sz;
  if (sf >= 1 && sf <= 100) motorFokus.speedPct = sf;
  if (dm <= 2) driveMode = dm;
  motorZoom.invertDir = (iz == 1);
  motorFokus.invertDir = (inf == 1);
}

// ==================== PEMBACA POTENSIO ANALOG HALUS (A1 ZOOM & A2 FOKUS) ====================
int readPotSmooth(uint8_t pin) {
  (void)analogRead(pin); // Buang 1 sampel perpindahan mux ADC
  long sum = 0;
  for (uint8_t i = 0; i < 8; i++) {
    sum += analogRead(pin);
  }
  return (int)(sum >> 3);
}

// Sensitivitas rentang langkah mengikuti slider Speed Zoom / Speed Fokus dari Sidebar:
// Speed 10% -> ~430 langkah/putaran (ekstra halus mikroskopis!)
// Speed 28% -> ~600 langkah/putaran (default Fokus halus & kalem!)
// Speed 45% -> ~780 langkah/putaran (default Zoom pas!)
// Speed 100% -> ~1330 langkah/putaran (sapu cepat)
long potRangeForSpeed(uint8_t speedPct) {
  return 330L + (long)speedPct * 10L;
}

void updatePotChannel(PotControl &pot, StepperMotor &motor) {
  int raw = readPotSmooth(pot.pin);
  if (!pot.initialized) {
    pot.bootAdc = raw;
    pot.filteredAdc = raw;
    pot.anchorAdc = raw;
    pot.initialized = true;
    return;
  }

  // Filter lembut 7/8 + 1/8 agar putaran potensio bekas mengalir mulus tidak loncat kaget
  pot.filteredAdc = (pot.filteredAdc * 7 + raw) >> 3;

  if (!pot.awake) {
    if (abs(pot.filteredAdc - pot.bootAdc) >= POT_WAKE_THRESHOLD_ADC) {
      pot.awake = true;
      pot.anchorAdc = pot.bootAdc;
    } else {
      return;
    }
  }

  int diffAdc = pot.filteredAdc - pot.anchorAdc;
  if (abs(diffAdc) >= POT_DEADBAND_ADC) {
    long rangeSteps = potRangeForSpeed(motor.speedPct);
    long deltaSteps = ((long)diffAdc * rangeSteps) / 1023L;
    // Batasi lonjakan per siklus (anti-loncat pada potensio volume tipe A logaritmik)
    if (deltaSteps > 35L)  deltaSteps = 35L;
    if (deltaSteps < -35L) deltaSteps = -35L;
    if (deltaSteps != 0) {
      pot.anchorAdc = pot.filteredAdc;
      queueSteps(motor, deltaSteps);
    }
  }
}

// ==================== BACA VOLTASE A0 (DETEKSI PIN KOSONG OTOMATIS) ====================
// Mengembalikan nilai voltase asli jika pembagi resistor terpasang,
// atau -1.0f jika pin A0 dibiarkan kosong (floating) agar tidak tampil angka palsu.
float readMotorVoltage() {
  // Uji cepat menggunakan pull-up internal (~35k Ohm) selama 60 mikrodetik:
  // Jika A0 kosong (floating), tegangan langsung naik ke ~5V (ADC >= 1010).
  // Jika dipasang 2x resistor pembagi (misal 2x 10k Ohm), ADC tertahan jauh di bawah 900.
  pinMode(VOLT_PIN, INPUT_PULLUP);
  delayMicroseconds(60);
  int pullCheck = analogRead(VOLT_PIN);
  pinMode(VOLT_PIN, INPUT);
  delayMicroseconds(80);

  if (pullCheck >= 1010) {
    return -1.0f; // Pin A0 kosong / tidak dipasang resistor
  }

  // Buang 1 pembacaan transisi, lalu rata-ratakan 8 sampel bersih
  (void)analogRead(VOLT_PIN);
  long sum = 0;
  for (uint8_t i = 0; i < 8; i++) {
    sum += analogRead(VOLT_PIN);
  }
  float avg = (float)sum / 8.0f;
  return (avg / 1023.0f) * ADC_REF_VOLT * VOLT_DIVIDER_RATIO;
}

void sendTelemetry() {
  float v = readMotorVoltage();
  bool zRun = (motorZoom.currentPos != motorZoom.targetPos);
  bool fRun = (motorFokus.currentPos != motorFokus.targetPos);

  const char* st = "IDLE";
  if (zRun && fRun)      st = "BOTH";
  else if (zRun)         st = "ZOOM";
  else if (fRun)         st = "FOKUS";

  // Format telemetri ke aplikasi Android MikroskopCam:
  // Dengan A0 terpasang : T,V:4.28,Z:120,F:-35,ST:IDLE
  // Dengan A0 kosong    : T,V:--,Z:120,F:-35,ST:IDLE
  Serial.print(F("T,V:"));
  if (v >= 0.0f) {
    Serial.print(v, 2);
  } else {
    Serial.print(F("--"));
  }
  Serial.print(F(",Z:"));
  Serial.print(motorZoom.currentPos);
  Serial.print(F(",F:"));
  Serial.print(motorFokus.currentPos);
  Serial.print(F(",ST:"));
  Serial.println(st);
}

// ==================== PARSER PERINTAH SERIAL ====================
void handleCommand(char* line) {
  while (*line == ' ' || *line == '\t') line++;
  if (*line == '\0') return;

  for (char* p = line; *p; p++) {
    if (*p >= 'a' && *p <= 'z') *p = *p - 'a' + 'A';
  }

  if (strcmp(line, "S") == 0 || strcmp(line, "STOP") == 0) {
    stopAllMotors();
    Serial.println(F("OK:STOP"));
    sendTelemetry();
  }
  else if (strcmp(line, "PING") == 0) {
    Serial.println(F("PONG"));
  }
  else if (strcmp(line, "STAT") == 0) {
    sendTelemetry();
  }
  else if (strcmp(line, "RZ") == 0) {
    motorZoom.currentPos = 0;
    motorZoom.targetPos = 0;
    Serial.println(F("OK:RZ"));
  }
  else if (strcmp(line, "RF") == 0) {
    motorFokus.currentPos = 0;
    motorFokus.targetPos = 0;
    Serial.println(F("OK:RF"));
  }
  else if (strncmp(line, "Z:", 2) == 0) {
    queueSteps(motorZoom, atol(line + 2));
  }
  else if (strncmp(line, "F:", 2) == 0) {
    queueSteps(motorFokus, atol(line + 2));
  }
  else if (strncmp(line, "SZ:", 3) == 0) {
    int spd = atoi(line + 3);
    if (spd < 1) spd = 1;
    if (spd > 100) spd = 100;
    motorZoom.speedPct = (uint8_t)spd;
    motorZoom.stepDelayUs = speedPctToDelayUs(motorZoom.speedPct);
    markSettingsDirty();
    Serial.print(F("OK:SZ:"));
    Serial.println(motorZoom.speedPct);
  }
  else if (strncmp(line, "SF:", 3) == 0) {
    int spd = atoi(line + 3);
    if (spd < 1) spd = 1;
    if (spd > 100) spd = 100;
    motorFokus.speedPct = (uint8_t)spd;
    motorFokus.stepDelayUs = speedPctToDelayUs(motorFokus.speedPct);
    markSettingsDirty();
    Serial.print(F("OK:SF:"));
    Serial.println(motorFokus.speedPct);
  }
  else if (strncmp(line, "M:", 2) == 0) {
    int m = atoi(line + 2);
    if (m >= 0 && m <= 2) {
      driveMode = (uint8_t)m;
      markSettingsDirty();
      Serial.print(F("OK:M:"));
      Serial.println(driveMode);
    }
  }
  else if (strncmp(line, "IZ:", 3) == 0) {
    motorZoom.invertDir = (atoi(line + 3) != 0);
    markSettingsDirty();
    Serial.print(F("OK:IZ:"));
    Serial.println(motorZoom.invertDir ? 1 : 0);
  }
  else if (strncmp(line, "IF:", 3) == 0) {
    motorFokus.invertDir = (atoi(line + 3) != 0);
    markSettingsDirty();
    Serial.print(F("OK:IF:"));
    Serial.println(motorFokus.invertDir ? 1 : 0);
  }
}

void readSerial() {
  while (Serial.available() > 0) {
    char c = (char)Serial.read();
    if (c == '\n' || c == '\r') {
      if (cmdLen > 0) {
        cmdBuf[cmdLen] = '\0';
        handleCommand(cmdBuf);
        cmdLen = 0;
      }
    } else if (cmdLen < sizeof(cmdBuf) - 1) {
      cmdBuf[cmdLen++] = c;
    }
  }
}

// ==================== SETUP & LOOP ====================
void setup() {
  for (uint8_t i = 0; i < 4; i++) {
    pinMode(ZOOM_PINS[i], OUTPUT);
    digitalWrite(ZOOM_PINS[i], LOW);
    pinMode(FOKUS_PINS[i], OUTPUT);
    digitalWrite(FOKUS_PINS[i], LOW);
  }
  pinMode(VOLT_PIN, INPUT);
  // INPUT_PULLUP mengunci pin kosong di 1023 stabil (0 noise bila potensio belum dipasang),
  // dan tetap bekerja mulus 0..1023 saat potensio 3-kaki (GND - A1/A2 - 5V) dipasang!
  pinMode(POT_ZOOM_PIN, INPUT_PULLUP);
  pinMode(POT_FOKUS_PIN, INPUT_PULLUP);

  loadSettingsFromEeprom();
  motorZoom.stepDelayUs  = speedPctToDelayUs(motorZoom.speedPct);
  motorFokus.stepDelayUs = speedPctToDelayUs(motorFokus.speedPct);

  Serial.begin(115200);
  delay(80);
  Serial.println(F("READY:MIKROSKOP_NANO_V1.4"));
  sendTelemetry();
}

void loop() {
  readSerial();

  unsigned long nowMs = millis();
  if (nowMs - lastPotSampleMs >= POT_SAMPLE_MS) {
    lastPotSampleMs = nowMs;
    updatePotChannel(potZoom, motorZoom);
    updatePotChannel(potFokus, motorFokus);
  }

  updateMotor(motorZoom);
  updateMotor(motorFokus);
  flushSettingsToEepromIfDue();

  if (nowMs - lastTelemetryMs >= TELEMETRY_MS) {
    lastTelemetryMs = nowMs;
    sendTelemetry();
  }
}
