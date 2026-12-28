# MarcaAI

Aplicativo Android para rastreamento inteligente de arremessos de basquete em tempo real utilizando visão computacional on-device (**YOLOv8 + LiteRT**).

## Funcionalidades

- **Detecção em tempo real (CameraX + LiteRT):** identifica a bola (`ball`) e o aro (`hoop`) com suporte a aceleração por GPU (OpenCL) e fallback automático para CPU.
- **Calibração de quadra:** posicionamento interativo da meia quadra (arraste, pinça para escala/rotação e ajuste fino dos 4 cantos) para mapear arremessos por zona.
- **Contagem automática de arremessos:** detecta tentativas, acertos, erros e sequências (*streaks*).
- **Teste com vídeo:** permite carregar um vídeo da galeria para testar a detecção e contagem sem precisar gravar ao vivo.
- **Resumo e Mapa de Calor:** exibe estatísticas gerais (*Overall*, *FT*, *3PT*), mapa de zonas da meia quadra e maiores sequências.
- **Histórico local:** salva sessões concluídas para consulta posterior.
- **Configurações personalizáveis:** sensibilidade de arremesso, sensibilidade de acerto, manter/excluir vídeos gravados e efeitos sonoros.

---

## Requisitos e Stack

- **Android Studio:** versão compatível com AGP `9.5.0`
- **JDK:** 17
- **Gradle:** 9.6.0 (via Wrapper)
- **Kotlin:** `2.2.10`
- **Android SDK:** `compileSdk 34`, `targetSdk 34`, `minSdk 26` (Android 8.0+)
- **Principais bibliotecas:**
  - CameraX `1.4.2`
  - LiteRT `1.4.2` (`litert` e `litert-gpu`)
  - Material Components `1.12.0` + ViewBinding
  - JUnit `4.13.2` + Robolectric `4.14.1`

---

## Como executar o projeto

1. **Clone o repositório** e abra a pasta no Android Studio.
2. **SDK local:** verifique se o arquivo `local.properties` na raiz aponta para o seu Android SDK (o Android Studio gera isso automaticamente ao abrir o projeto):
   ```properties
   sdk.dir=C\:\\Users\\SEU_USUARIO\\AppData\\Local\\Android\\Sdk
   ```
3. **Modelo de IA:** confirme que o arquivo `app/src/main/assets/best.tflite` está presente.
4. **Sincronize o Gradle** e execute o app em um **dispositivo físico** (recomendado para uso da câmera e aceleração por GPU).
5. **Rodar testes unitários:**
   ```bash
   ./gradlew testDebugUnitTest
   ```

---

## O que mudar para adaptar ou reutilizar este projeto

Se você quiser usar este projeto como base para o seu próprio app ou adaptá-lo para outro modelo/esporte, estes são os principais pontos de alteração:

### 1. Identidade do aplicativo (pacote, nome e ícone)
- **`app/build.gradle.kts`:** altere `namespace`, `applicationId`, `versionCode` e `versionName`.
- **`app/src/main/res/values/strings.xml`:** altere `app_name` e os textos da interface.
- **`app/src/main/res/values/colors.xml` e `themes.xml`:** personalize cores e tema.
- **`app/src/main/res/mipmap-*`:** substitua os ícones do app.

### 2. Modelo de IA (YOLOv8 / LiteRT)
- **Arquivo do modelo:** substitua `app/src/main/assets/best.tflite` pelo seu modelo `.tflite`.
- **Configuração do detector (`app/src/main/java/com/marcaai/app/ai/YoloTFLiteDetector.kt`):**
  - Entrada esperada atualmente: `Float32 [1, 3, 640, 640]` (NCHW planar RGB normalizado em `[0.0, 1.0]`).
  - Saída esperada: `Float32 [1, 6, 8400]` (`[cx, cy, w, h, scoreBall, scoreHoop]`).
  - Classes: `0 = "ball"`, `1 = "hoop"`.
  - Caso mude o nome do arquivo, dimensões, formato de entrada/saída, classes, thresholds de confiança/IoU ou uso de GPU delegate, ajuste as constantes e o pré/pós-processamento em `YoloTFLiteDetector.kt`.
- **Compressão no APK:** em `app/build.gradle.kts`, `noCompress += "tflite"` deve ser mantido para o LiteRT conseguir mapear o modelo em memória.

### 3. Lógica de rastreamento e contagem de arremessos
- **`app/src/main/java/com/marcaai/app/ai/ShotTracker.kt` e `ShotCounter.kt`:** concentram as regras de trajetória, detecção de tentativa e validação de acerto/erro.
- **`app/src/main/java/com/marcaai/app/data/SettingsRepository.kt` e `SettingsActivity.kt`:** controlam as opções de sensibilidade e comportamento do app.

### 4. Quadra, calibração e zonas de arremesso
- **`app/src/main/java/com/marcaai/app/court/CourtCalibration.kt`:** cálculo de homografia/perspectiva da quadra.
- **`app/src/main/java/com/marcaai/app/model/CourtZone.kt`:** definição das zonas da meia quadra.
- **`app/src/main/java/com/marcaai/app/ui/view/`:** componentes visuais de calibração (`CalibrationOverlayView`), desenho da quadra (`HalfCourtRenderer`), mapa de calor (`CourtHeatmapView`) e caixas de detecção (`DetectionOverlayView`).

### 5. Efeitos sonoros
- Substitua os arquivos em `app/src/main/res/raw/sound_acerto.wav` e `app/src/main/res/raw/sound_erro.wav` (gerenciados por `sound/SoundPlayer.kt`).

### 6. Persistência de dados
- **`app/src/main/java/com/marcaai/app/data/SessionRepository.kt`:** atualmente salva o histórico localmente no dispositivo. Se quiser sincronizar na nuvem (Firebase, Supabase ou API própria), este é o ponto principal para integrar.

### 7. Build de produção (Release)
- Em `app/build.gradle.kts`, configure `signingConfigs` com sua keystore e avalie habilitar `isMinifyEnabled = true` ajustando regras em `app/proguard-rules.pro`.

---

## Estrutura do Projeto

```text
app/src/main/
├── assets/
│   └── best.tflite                 # Modelo YOLOv8 em formato TFLite/LiteRT
├── java/com/marcaai/app/
│   ├── ai/                         # Detector YOLO, ShotTracker, ShotCounter
│   ├── court/                      # Calibração e homografia da quadra
│   ├── data/                       # Repositórios de sessões e configurações
│   ├── model/                      # Modelos de dados e zonas da quadra
│   ├── sound/                      # Reprodução de efeitos sonoros
│   ├── ui/view/                    # Views customizadas (overlays, quadra, heatmap)
│   └── *Activity.kt                # Telas (Main, Calibration, Recording, VideoTest, Summary, History, Settings)
└── res/
    ├── layout/                     # Layouts XML (ViewBinding)
    ├── raw/                        # Sons de acerto e erro
    └── values/                     # Strings, cores e temas
```
