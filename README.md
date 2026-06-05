# Bluetooth-Based Context Aware Safety and Voice Alert System

## Overview

The Bluetooth-Based Context Aware Safety and Voice Alert System is an Android application developed using **Kotlin**. The application enhances user safety while using wireless Bluetooth earphones by continuously monitoring Bluetooth connectivity, estimating the distance between devices using RSSI (Received Signal Strength Indicator), analyzing ambient sound levels, and detecting predefined voice keywords through offline speech recognition.

The system generates notifications whenever predefined safety conditions are triggered, enabling users to remain aware of their surroundings without requiring an internet connection.

---

## Features

* Real-time Bluetooth connection monitoring
* RSSI-based distance estimation
* Ambient sound level detection
* Offline speech recognition using the Vosk model
* Background service for continuous monitoring
* Instant notification alerts
* Fully offline operation

---

## Technologies Used

| Technology                                | Purpose                         |
| ----------------------------------------- | ------------------------------- |
| Kotlin                                    | Android application development |
| Android Studio                            | Development environment         |
| Android Bluetooth API                     | Bluetooth communication         |
| RSSI (Received Signal Strength Indicator) | Distance estimation             |
| Vosk Speech Recognition                   | Offline keyword detection       |
| Android Services                          | Background processing           |
| MediaRecorder / Audio APIs                | Ambient sound analysis          |
| Notification Manager                      | Alert generation                |

---

## System Workflow

1. The user connects Bluetooth earphones to the smartphone.
2. The application continuously monitors the Bluetooth connection status.
3. RSSI values are collected to estimate the approximate distance between devices.
4. The smartphone microphone captures environmental sounds for analysis.
5. The Vosk speech recognition model detects predefined voice keywords.
6. When a predefined condition is met, the application generates an alert notification.

---

## Project Structure

```text
BluetoothSoundPrototype/
│
├── app/
│   ├── src/
│   │   ├── main/
│   │   │   ├── java/
│   │   │   ├── assets/
│   │   │   │   └── vosk-model/
│   │   │   └── AndroidManifest.xml
│   └── build.gradle
│
└── README.md
```

---

## Installation

### Prerequisites

* Android Studio
* JDK 8 or above
* Android SDK
* Android device with Bluetooth support

### Steps

```bash
git clone https://github.com/your-username/BluetoothSoundPrototype.git
```

1. Open the project in Android Studio.
2. Place the Vosk model inside:

```text
app/src/main/assets/vosk-model/
```

3. Build and run the application on an Android device.

---

## Permissions Required

* BLUETOOTH
* BLUETOOTH_ADMIN
* BLUETOOTH_CONNECT
* BLUETOOTH_SCAN
* RECORD_AUDIO
* FOREGROUND_SERVICE
* POST_NOTIFICATIONS

---

## Core Components

### Bluetooth Monitoring

Tracks the connection status of the paired Bluetooth earphones in real time.

### RSSI-Based Distance Estimation

Uses RSSI values to estimate the approximate distance between the smartphone and the connected Bluetooth device.

### Ambient Sound Analysis

Captures and evaluates surrounding sound intensity using the device microphone.

### Offline Speech Recognition

Implements the Vosk speech recognition model to detect predefined keywords without internet connectivity.

### Notification System

Generates alerts whenever safety thresholds or predefined conditions are reached.

---

## Applications

* Personal safety monitoring
* Smart wearable systems
* Context-aware mobile applications
* Assistive technology solutions

---

## Future Enhancements

* Machine learning-based sound classification
* GPS-enabled emergency location sharing
* Smartwatch integration
* Multi-language voice recognition
* Cloud synchronization

---

## Author

Thallapelli Sindhu

Department of Information Technology

Gokaraju Rangaraju Institute of Engineering and Technology (GRIET)

---

## License

This project is developed for academic and educational purposes and may be extended for research and learning applications.
