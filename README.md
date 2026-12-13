# Searchable PDF for Android

A native Kotlin Android app that turns scanned PDFs with Latin-script text into searchable PDFs. It uses Android's `PdfRenderer` to render each original page, ML Kit Text Recognition to recognize text on-device, and PDFBox-Android to export the page image with an invisible, selectable text layer.

The original PDF is not modified. Non-text page artwork is retained visually as a high-resolution page background; the exported page backgrounds are rasterized.

Build with Android Studio or Gradle using JDK 17 and Android SDK 35. No storage permission is needed: the app uses Android's document picker to read and save PDFs.
