# EDM LLM

**EDM LABS · Personal on-device AI for Android**

EDM LLM is a private Android application for running language models locally on the device. The project is based on the existing Omdroid Agent runtime and is being adapted into a standalone personal AI app.

## Project goals

- Run supported GGUF language models locally on Android.
- Keep inference and conversation data on the device.
- Download and manage model files, including multi-shard GGUF models.
- Check device/runtime compatibility before starting a model.
- Provide a clean dark interface branded as **EDM LLM** by **EDM LABS**.
- Preserve the existing llama.cpp / TensorFold execution paths and Android integration while the app is customized.

## Current state

This is an actively modified personal fork. Not every planned feature is complete. Model availability and performance depend on the exact model files, Android device, memory, storage, GPU driver, and runtime compatibility.

The current Android release target is the TensorFold/Agent variant:

```bash
./gradlew --no-daemon :app:assembleTensorfoldRelease
```

The GitHub Actions workflow `.github/workflows/build-agent-apk.yml` can build and publish an APK artifact when the required runner steps succeed.

## Development

- Android / Kotlin, Java 17
- Gradle build
- Local inference through the bundled runtime
- Native Android host with a WebView-based chat interface

Clone with submodules:

```bash
git clone --recursive https://github.com/carazovedemc-png/omdroid.git
cd omdroid
```

Build the personal Agent APK:

```bash
./gradlew --no-daemon :app:assembleTensorfoldRelease
```

## Project identity

- App: **EDM LLM**
- Studio: **EDM LABS**
- Scope: personal Android AI application

This repository is a personal fork. Upstream project names and documentation are not the product identity of EDM LLM. Third-party components retain their respective licenses; see the included license files and notices.
