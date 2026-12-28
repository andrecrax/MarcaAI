Coloque o modelo YOLOv8 exportado para TensorFlow Lite / LiteRT neste diretório com o nome:

best.tflite

Configuração esperada pelo YoloTFLiteDetector:
- Entrada: Float32 [1, 3, 640, 640] (NCHW planar RGB normalizado em [0.0, 1.0])
- Saída: Float32 [1, 6, 8400] ([cx, cy, w, h, scoreBall, scoreHoop])
- Classes:
  0 = ball
  1 = hoop
