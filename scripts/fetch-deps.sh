#!/usr/bin/env bash
# Downloads what isn't in git: the sherpa-onnx Android library (~50 MB) and the
# Nemotron speech model (~650 MB). Safe to re-run; finished downloads are skipped.
#
# --npu [SOC]  Also set up the NPU version for Snapdragon phones: Qualcomm's QNN runtime is
#              added to sherpa-onnx, and Nemotron 3.5 compiled for the phone's chip is
#              downloaded (~420 MB). SOC is e.g. SM8850 (Snapdragon 8 Elite Gen 5); without it,
#              it's read from the phone connected over adb.
set -euo pipefail
cd "$(dirname "$0")/.."

SHERPA_VERSION=2.0.2
MODEL=sherpa-onnx-nemotron-speech-streaming-en-0.6b-560ms-int8-2026-04-25
RELEASES=https://github.com/k2-fsa/sherpa-onnx/releases/download
# A sherpa-onnx demo APK built with QNN; the only published source of its QNN-enabled JNI
# library. Qualcomm's runtime libraries come from the same APK.
QNN_APK=https://huggingface.co/csukuangfj2/sherpa-onnx-apk/resolve/09728f4d11587dc56296a98dd4c90630b1203d6a/qnn-vad-asr-simulated-streaming/2.0.2/sherpa-onnx-2.0.2-qnn-arm64-v8a-simulated_streaming_asr-zh-SM8850_5-seconds-paraformer_zh_2023_03_28_int8.apk
# Chips sherpa-onnx publishes compiled Nemotron 3.5 models for.
NPU_SOCS="SM8450 SM8475 SM8550 SM8650 SM8750 SM8845 SM8850"

npu=false
soc=""
if [ "${1:-}" = "--npu" ]; then
    npu=true
    soc="${2:-}"
    if [ -z "$soc" ]; then
        soc=$(adb shell getprop ro.soc.model 2>/dev/null | tr -d '\r') ||
            { echo "No phone found over adb; pass the chip, e.g. --npu SM8850." >&2; exit 1; }
    fi
    case " $NPU_SOCS " in
        *" $soc "*) ;;
        *) echo "No NPU model for chip '$soc'. Supported: $NPU_SOCS" >&2; exit 1 ;;
    esac
fi

download() { # url, destination
    curl -fL --progress-bar -o "$2.part" "$1"
    mv "$2.part" "$2"
}

# Unpacks into a scratch folder first: an interrupted unpack must not leave a model folder
# that has tokens.txt (so it is skipped next time) but truncated .onnx files.
unpack() { # archive, folder inside it
    rm -rf models/.unpack
    mkdir -p models/.unpack
    tar -xjf "$1" -C models/.unpack
    rm -rf "models/$2"
    mv "models/.unpack/$2" "models/$2"
    rm -rf models/.unpack "$1"
}

aar="app/libs/sherpa-onnx-$SHERPA_VERSION.aar"
if [ ! -f "$aar" ]; then
    echo "Downloading sherpa-onnx $SHERPA_VERSION..."
    mkdir -p app/libs
    download "$RELEASES/v$SHERPA_VERSION/sherpa-onnx-$SHERPA_VERSION.aar" "$aar"
fi

if [ ! -f "models/$MODEL/tokens.txt" ]; then
    echo "Downloading the speech model (~650 MB)..."
    mkdir -p models
    # A finished download is only renamed from .part once complete, so it can be reused.
    [ -f "models/$MODEL.tar.bz2" ] || download "$RELEASES/asr-models/$MODEL.tar.bz2" "models/$MODEL.tar.bz2"
    echo "Unpacking..."
    unpack "models/$MODEL.tar.bz2" "$MODEL"
fi

if $npu; then
    qnn_aar="app/libs/sherpa-onnx-$SHERPA_VERSION-qnn.aar"
    if [ ! -f "$qnn_aar" ]; then
        echo "Downloading sherpa-onnx with Qualcomm QNN (~350 MB, only a few libraries are kept)..."
        work=$(mktemp -d)
        trap 'rm -rf "$work"' EXIT
        download "$QNN_APK" "$work/qnn.apk"
        echo "02488c090b313ebde1ada9f127d9c9539ddfe742c20bc42f5698d13616eddd7a  $work/qnn.apk" | sha256sum -c -
        # The JNI library built with QNN, plus Qualcomm's runtime for every NPU generation
        # (Hexagon v68 to v81), so the app works on any supported Snapdragon.
        mkdir -p "$work/jni/arm64-v8a"
        unzip -q -j "$work/qnn.apk" -d "$work/jni/arm64-v8a" \
            'lib/arm64-v8a/libsherpa-onnx-jni.so' 'lib/arm64-v8a/libonnxruntime.so' \
            'lib/arm64-v8a/libQnnHtp.so' 'lib/arm64-v8a/libQnnSystem.so' \
            'lib/arm64-v8a/libQnnHtpV*Stub.so' 'lib/arm64-v8a/libQnnHtpV*Skel.so'
        # Same Kotlin API as the plain library, with the arm64 native code swapped out.
        cp "$aar" "$work/qnn.aar"
        (cd "$work" && zip -q -d qnn.aar 'jni/*' && zip -q -0 qnn.aar jni/arm64-v8a/*.so)
        mv "$work/qnn.aar" "$qnn_aar"
        rm -r "$work"
    fi

    npu_model="sherpa-onnx-qnn-$soc-binary-nemotron-3.5-asr-streaming-0.6b-560ms"
    if [ ! -f "models/$npu_model/tokens.txt" ]; then
        echo "Downloading the NPU speech model for $soc (~420 MB)..."
        mkdir -p models
        [ -f "models/$npu_model.tar.bz2" ] ||
            download "$RELEASES/asr-models-qnn-binary-3/$npu_model.tar.bz2" "models/$npu_model.tar.bz2"
        echo "Unpacking..."
        unpack "models/$npu_model.tar.bz2" "$npu_model"
    fi
    echo "$soc" > "models/$npu_model/soc.txt"
fi

echo "Done. Next: ./gradlew installDebug, then scripts/install-model.sh"
