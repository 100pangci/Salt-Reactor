// Salt Reactor - spectrum analysis replicated from the Web Audio AnalyserNode.
// SPDX-License-Identifier: MIT
//
// reactor-webgl drives the control rods from analyser.getByteFrequencyData()
// with fftSize = 2048. Chromium computes, for every update:
//   1. down-mix stereo to mono as 0.5 * (L + R)
//   2. multiply the most recent 2048 samples by a Blackman window
//      w[i] = 0.42 - 0.5 cos(2*pi*i/N) + 0.08 cos(4*pi*i/N)
//   3. forward FFT, magnitude = |X[k]| / N  (bins 0 .. N/2-1)
//   4. smooth in the linear magnitude domain:  m = k*m + (1-k)*new,  k = 0.75
//   5. dB = 20*log10(m), byte = clamp(255 * (dB + 100) / 70, 0, 255)
// This file reproduces that pipeline exactly so the rods move like the original.
using System;

namespace SaltReactor.Audio
{
    internal sealed class FftSpectrum
    {
        public const int Size = 2048;
        public const int BinCount = Size / 2;
        private const int RingSize = 4096;

        private readonly double[] window = new double[Size];
        private readonly double[] cosTable = new double[Size / 2];
        private readonly double[] sinTable = new double[Size / 2];
        private readonly int[] reversed = new int[Size];
        private readonly double[] real = new double[Size];
        private readonly double[] imag = new double[Size];
        private readonly double[] mono = new double[RingSize];
        private readonly float[] magnitude = new float[BinCount];
        private readonly byte[] bytes = new byte[BinCount];
        private readonly float[] wave = new float[Size];
        private readonly object gate = new object();

        private int writeIndex;
        private double smoothing = 0.75;
        private bool analysed;

        public FftSpectrum()
        {
            for (int i = 0; i < Size; i++)
            {
                double x = (double)i / Size;
                window[i] = 0.42 - 0.5 * Math.Cos(2 * Math.PI * x) + 0.08 * Math.Cos(4 * Math.PI * x);
            }
            for (int i = 0; i < Size / 2; i++)
            {
                double angle = -2 * Math.PI * i / Size;
                cosTable[i] = Math.Cos(angle);
                sinTable[i] = Math.Sin(angle);
            }
            // Bit-reversal permutation table for the radix-2 FFT.
            int bits = 0;
            while ((1 << bits) < Size) bits++;
            for (int i = 0; i < Size; i++)
            {
                int r = 0;
                for (int b = 0; b < bits; b++)
                {
                    if ((i & (1 << b)) != 0) r |= 1 << (bits - 1 - b);
                }
                reversed[i] = r;
            }
        }

        public double Smoothing
        {
            get { lock (gate) { return smoothing; } }
            set { lock (gate) { smoothing = Math.Min(1.0, Math.Max(0.0, value)); } }
        }

        public int SampleRate { get; set; }

        /// <summary>Appends one frame of interleaved stereo PCM (16-bit).</summary>
        public void PushStereo16(short left, short right)
        {
            PushMono(0.5 * (left / 32768.0 + right / 32768.0));
        }

        /// <summary>Appends one frame of interleaved stereo PCM (32-bit integer).</summary>
        public void PushStereo32(int left, int right)
        {
            PushMono(0.5 * ((double)left / 2147483648.0 + (double)right / 2147483648.0));
        }

        /// <summary>Appends one frame of interleaved stereo PCM (32-bit float, nominal ±1.0).</summary>
        public void PushStereoFloat(float left, float right)
        {
            PushMono(0.5 * ((double)left + (double)right));
        }

        private void PushMono(double sample)
        {
            lock (gate)
            {
                mono[writeIndex] = sample;
                writeIndex = (writeIndex + 1) & (RingSize - 1);
            }
        }

        public void PushSilence(int frames)
        {
            lock (gate)
            {
                for (int i = 0; i < frames; i++)
                {
                    mono[writeIndex] = 0;
                    writeIndex = (writeIndex + 1) & (RingSize - 1);
                }
            }
        }

        public void Reset()
        {
            lock (gate)
            {
                Array.Clear(mono, 0, mono.Length);
                Array.Clear(magnitude, 0, magnitude.Length);
                Array.Clear(bytes, 0, bytes.Length);
                writeIndex = 0;
                analysed = false;
            }
        }

        /// <summary>
        /// Runs one Chromium-equivalent analysis over the most recent 2048 samples.
        /// Must be called at the display rate, which mirrors Web Audio calling
        /// getByteFrequencyData() once per rendered frame.
        /// </summary>
        public void Analyse()
        {
            lock (gate)
            {
                int start = (writeIndex - Size + RingSize) & (RingSize - 1);
                for (int i = 0; i < Size; i++)
                {
                    int index = (start + i) & (RingSize - 1);
                    double value = mono[index] * window[i];
                    int target = reversed[i];
                    real[target] = value;
                    imag[target] = 0;
                }

                for (int length = 2; length <= Size; length <<= 1)
                {
                    int half = length / 2;
                    int step = Size / length;
                    for (int block = 0; block < Size; block += length)
                    {
                        for (int j = 0; j < half; j++)
                        {
                            int even = block + j;
                            int odd = even + half;
                            int twiddle = j * step;
                            double wr = cosTable[twiddle];
                            double wi = sinTable[twiddle];
                            double tr = real[odd] * wr - imag[odd] * wi;
                            double ti = real[odd] * wi + imag[odd] * wr;
                            real[odd] = real[even] - tr;
                            imag[odd] = imag[even] - ti;
                            real[even] += tr;
                            imag[even] += ti;
                        }
                    }
                }

                double magnitudeScale = 1.0 / Size;
                double k = smoothing;
                for (int i = 0; i < BinCount; i++)
                {
                    double magnitudeValue = Math.Sqrt(real[i] * real[i] + imag[i] * imag[i]) * magnitudeScale;
                    double smoothed = k * magnitude[i] + (1 - k) * magnitudeValue;
                    if (double.IsNaN(smoothed) || double.IsInfinity(smoothed)) smoothed = 0;
                    magnitude[i] = (float)smoothed;

                    double decibels = 20.0 * Math.Log10(smoothed);
                    double scaled = 255.0 * (decibels + 100.0) / 70.0;
                    if (scaled < 0) scaled = 0;
                    if (scaled > 255) scaled = 255;
                    bytes[i] = (byte)scaled;
                }
                analysed = true;
            }
        }

        public byte[] CopyBytes()
        {
            lock (gate)
            {
                var copy = new byte[BinCount];
                Array.Copy(bytes, copy, BinCount);
                return copy;
            }
        }

        /// <summary>Copies the most recent 2048 mono samples, matching getFloatTimeDomainData.</summary>
        public float[] CopyWave()
        {
            lock (gate)
            {
                int start = (writeIndex - Size + RingSize) & (RingSize - 1);
                for (int i = 0; i < Size; i++)
                {
                    wave[i] = (float)mono[(start + i) & (RingSize - 1)];
                }
                return wave;
            }
        }

        /// <summary>RMS of the most recent 2048 mono samples, mirroring app.js' energy term.</summary>
        public double Rms()
        {
            lock (gate)
            {
                int start = (writeIndex - Size + RingSize) & (RingSize - 1);
                double sum = 0;
                for (int i = 0; i < Size; i++)
                {
                    double value = mono[(start + i) & (RingSize - 1)];
                    sum += value * value;
                }
                return Math.Sqrt(sum / Size);
            }
        }

        public bool HasAnalysed
        {
            get { lock (gate) { return analysed; } }
        }
    }
}
