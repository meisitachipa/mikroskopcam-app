/*
 * =====================================================================
 *  MIKROSKOP KAMERA HP — FIRMWARE ARDUINO NANO V3 (ATmega328P)
 *  Driver : 2x Mini L298N (MX1508) untuk Motor Stepper Zoom & Fokus
 *  Koneksi: USB OTG Serial 115200 baud <-> Aplikasi Android
 *  Tanpa library tambahan (langsung compile di Arduino IDE / ArduinoDroid)
 * =====================================================================
 *
 *  JALUR PIN ARDUINO NANO V3:
 *    - D2, D3, D4, D5  -> INT1, INT2, INT3, INT4 Mini L298N #1 (ZOOM)
 *    - D6, D7, D8, D9  -> INT1, INT2, INT3, INT4 Mini L298N #2 (FOKUS)
 *    - GND             -> (-) Charger 5V 2A & (-) kedua Mini L298N
 *    - A0 (opsional)   -> Pembagi tegangan 2x 10k Ohm dari (+) motor
 *
 *  PERINTAH SERIAL (115200 baud, akhiri dengan Newline / Enter):
 *    Z:20     -> Gerak ZOOM maju 20 langkah (negatif untuk mundur, misal Z:-20)
 *    F:15     -> Gerak FOKUS maju 15 langkah (negatif untuk mundur, misal F:-15)
 *    SZ:50    -> Atur kecepatan ZOOM (1 = paling pelan, 100 = paling cepat aman)
 *    SF:50    -> Atur kecepatan FOKUS (1 = paling pelan, 100 = paling cepat aman)
 *    M:1      -> Mode motor: 0=Hemat (Wave), 1=Halus (Half-Step), 2=Kuat (Full-Step)
 *    IZ:1     -> Balik arah ZOOM (0=normal, 1=terbalik)
 *    IF:1     -> Balik arah FOKUS (0=normal, 1=terbalik)
 *    RZ / RF  -> Reset angka posisi ZOOM / FOKUS ke 0
 *    S        -> STOP darurat semua motor & matikan arus
 *    STAT     -> Minta laporan voltase & status sekarang
 *    PING     -> Balas PONG (cek koneksi aplikasi)
 * =====================================================================
 */

// ==================== KONFIGURASI PIN ====================
const uint8_t ZOOM_PINS[4]  = {2, 3, 4, 5}; // D2, D3, D4, D5 -> Mini L298N #1
const uint8_t FOKUS_PINS[4] = {6, 7, 8, 9}; // D6, D7, D8, D9 -> Mini L298N #2
const uint8_t VOLT_PIN      = A0;           // Opsional: pembagi 2x 10k Ohm

// ==================== BATAS AMAN MOTOR (ANTI KEBAKAR) ====================
// Jeda antar langkah dalam mikrodetik (us):
// Makin KECIL angkanya = makin CEPAT. Dibatasi ketat agar motor mini tidak stall/panas.
const unsigned long MIN_STEP_DELAY_US = 2500UL;  // Batas tercepat aman (~400 step/detik)
const unsigned long MAX_STEP_DELAY_US = 22000UL; // Batas terlambat (~45 step/detik)

// Otomatis matikan arus ke motor (0 mA) setelah berhenti sekian ms:
const unsigned long IDLE_OFF_MS       = 120UL;

// Batas aman jalan terus-menerus tanpa henti (anti lupa / tombol nyangkut):
const unsigned long MAX_CONT_RUN_MS   = 8000UL;

// Batas maksimal langkah dalam 1 perintah:
const long MAX_SINGLE_CMD_STEPS       = 2000L;

// Kalibrasi pembagi tegangan A0 (2x resistor sama besar = faktor 2.0)
// Ubah sedikit jika angka voltase agak meleset dari multitester (misal 1.98 atau 2.04)
const float VOLT_DIVIDER_RATIO        = 2.0f;
const float ADC_REF_VOLT              = 5.0f;

// Interval kirim data status/voltase ke HUD bar atas HP (ms)
const unsigned long TELEMETRY_MS      = 500UL;

// ==================== POLA STEPPER BIPOLAR ====================
// Mode 0: Wave Drive (1 koil aktif — paling hemat arus & paling dingin)
const uint8_t SEQ_WAVE[4][4] = {
  {1, 0, 0, 0},
  {0, 0, 1, 0},
  {0, 1, 0, 0},
  {0, 0, 0, 1}
};

// Mode 1: Half-Step (halus banget untuk fokus mikroskop, default)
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

// Mode 2: Full-Step (2 koil aktif — torsi paling kuat jika mekanik agak seret)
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
  uint8_t speedPct;            // 1..100
  unsigned long stepDelayUs;
  unsigned long lastStepUs;
  unsigned long lastActiveMs;
  unsigned long runStartMs;
  bool energized;
  bool running;
  bool invertDir;
};

StepperMotor motorZoom  = {ZOOM_PINS,  0, 0, 0, 55, 6500UL, 0, 0, 0, false, false, false};
StepperMotor motorFokus = {FOKUS_PINS, 0, 0, 0, 45, 8500UL, 0, 0, 0, false, false, false};

uint8_t driveMode = 1; // 0=Wave, 1=Half-Step (default), 2=Full-Step
unsigned long lastTelemetryMs = 0;

// Buffer perintah serial (tanpa String agar RAM Nano stabil 100%)
char cmdBuf[40];
uint8_t cmdLen = 0;

// ==================== FUNGSI BANTU MOTOR ====================
unsigned long speedPctToDelayUs(uint8_t pct) {
  if (pct < 1) pct = 1;
  if (pct > 100) pct = 100;
  // Pemetaan linear terbalik: pct=1 -> MAX_STEP_DELAY_US, pct=100 -> MIN_STEP_DELAY_US
  return MAX_STEP_DELAY_US - ((unsigned long)(pct - 1) * (MAX_STEP_DELAY_US - MIN_STEP_DELAY_US)) / 99UL;
}

void releaseMotor(StepperMotor &m) {
  for (uint8_t i = 0; i < 4; i++) {
    digitalWrite(m.pins[i], LOW);
  }
  m.energized = false;
  m.running = false;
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
  if (deltaSteps > MAX_SINGLE_CMD_STEPS)  deltaSteps = MAX_SINGLE_CMD_STEPS;
  if (deltaSteps < -MAX_SINGLE_CMD_STEPS) deltaSteps = -MAX_SINGLE_CMD_STEPS;
  if (deltaSteps == 0) return;

  if (!m.running) {
    m.runStartMs = millis();
  }
  m.targetPos = m.currentPos + deltaSteps;
  m.running = true;
}

void updateMotor(StepperMotor &m) {
  unsigned long nowUs = micros();
  unsigned long nowMs = millis();

  if (m.currentPos != m.targetPos) {
    // Proteksi anti-nyangkut: hentikan jika jalan terus > MAX_CONT_RUN_MS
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
    // Auto-Off: matikan arus kumparan begitu selesai bergerak (0 mA, motor adem!)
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

// ==================== BACA VOLTASE A0 ====================
float readMotorVoltage() {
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

  // Format ringan untuk HUD bar atas aplikasi Android:
  // Contoh: T,V:4.28,Z:120,F:-35,ST:IDLE
  Serial.print(F("T,V:"));
  Serial.print(v, 2);
  Serial.print(F(",Z:"));
  Serial.print(motorZoom.currentPos);
  Serial.print(F(",F:"));
  Serial.print(motorFokus.currentPos);
  Serial.print(F(",ST:"));
  Serial.println(st);
}

// ==================== PROSES PERINTAH SERIAL ====================
void handleCommand(char* line) {
  // Trim spasi/CR di awal atau akhir
  while (*line == ' ' || *line == '\t') line++;
  if (*line == '\0') return;

  // Ubah huruf kecil jadi besar supaya gampang dites manual di Serial Monitor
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
    long steps = atol(line + 2);
    queueSteps(motorZoom, steps);
  }
  else if (strncmp(line, "F:", 2) == 0) {
    long steps = atol(line + 2);
    queueSteps(motorFokus, steps);
  }
  else if (strncmp(line, "SZ:", 3) == 0) {
    int spd = atoi(line + 3);
    if (spd < 1) spd = 1;
    if (spd > 100) spd = 100;
    motorZoom.speedPct = (uint8_t)spd;
    motorZoom.stepDelayUs = speedPctToDelayUs(motorZoom.speedPct);
    Serial.print(F("OK:SZ:"));
    Serial.println(motorZoom.speedPct);
  }
  else if (strncmp(line, "SF:", 3) == 0) {
    int spd = atoi(line + 3);
    if (spd < 1) spd = 1;
    if (spd > 100) spd = 100;
    motorFokus.speedPct = (uint8_t)spd;
    motorFokus.stepDelayUs = speedPctToDelayUs(motorFokus.speedPct);
    Serial.print(F("OK:SF:"));
    Serial.println(motorFokus.speedPct);
  }
  else if (strncmp(line, "M:", 2) == 0) {
    int m = atoi(line + 2);
    if (m >= 0 && m <= 2) {
      driveMode = (uint8_t)m;
      Serial.print(F("OK:M:"));
      Serial.println(driveMode);
    }
  }
  else if (strncmp(line, "IZ:", 3) == 0) {
    motorZoom.invertDir = (atoi(line + 3) != 0);
    Serial.print(F("OK:IZ:"));
    Serial.println(motorZoom.invertDir ? 1 : 0);
  }
  else if (strncmp(line, "IF:", 3) == 0) {
    motorFokus.invertDir = (atoi(line + 3) != 0);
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

  motorZoom.stepDelayUs  = speedPctToDelayUs(motorZoom.speedPct);
  motorFokus.stepDelayUs = speedPctToDelayUs(motorFokus.speedPct);

  Serial.begin(115200);
  delay(100);
  Serial.println(F("READY:MIKROSKOP_NANO_V1"));
  sendTelemetry();
}

void loop() {
  readSerial();
  updateMotor(motorZoom);
  updateMotor(motorFokus);

  unsigned long nowMs = millis();
  if (nowMs - lastTelemetryMs >= TELEMETRY_MS) {
    lastTelemetryMs = nowMs;
    sendTelemetry();
  }
}
