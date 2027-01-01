// The setup exe carries the app at its end:
//   [program image][payload.zip][manifest.json][int64 manifest length][int64 payload length]["XMSETUP1"]
// Reading it needs no extraction to %TEMP%: the zip is read in place through a window onto the exe file.
using System;
using System.IO;
using System.Text;
using System.Web.Script.Serialization;

namespace XMusicSetup
{
    internal sealed class Manifest
    {
        public string Version { get; set; }
        public string Sha256 { get; set; }
        public long UnpackedMb { get; set; }
    }

    internal sealed class Payload
    {
        private const string Magic = "XMSETUP1";
        public const string UninstallMagic = "XMUNIN01";
        public string ExePath;

        private static bool ReadExact(Stream s, byte[] buf, int count)
        {
            int off = 0;
            while (off < count)
            {
                int n = s.Read(buf, off, count - off);
                if (n <= 0) return false;
                off += n;
            }
            return true;
        }

        private static long UnsignedEnd(Stream fs)
        {
            if (fs.Length < 64) return fs.Length;
            var dos = new byte[64];
            fs.Seek(0, SeekOrigin.Begin);
            if (!ReadExact(fs, dos, 64) || dos[0] != 'M' || dos[1] != 'Z') return fs.Length;
            int pe = BitConverter.ToInt32(dos, 60);
            if (pe <= 0 || pe + 24 > fs.Length) return fs.Length;
            var coff = new byte[24];
            fs.Seek(pe, SeekOrigin.Begin);
            if (!ReadExact(fs, coff, 24) || coff[0] != 'P' || coff[1] != 'E' || coff[2] != 0 || coff[3] != 0)
                return fs.Length;
            ushort optSize = BitConverter.ToUInt16(coff, 20);
            long optStart = pe + 24;
            if (optSize < 136 || optStart + optSize > fs.Length) return fs.Length;
            var optHdr = new byte[Math.Min((int)optSize, 256)];
            fs.Seek(optStart, SeekOrigin.Begin);
            if (!ReadExact(fs, optHdr, optHdr.Length)) return fs.Length;
            ushort magic = BitConverter.ToUInt16(optHdr, 0);
            int dirBase = magic == 0x10B ? 96 : magic == 0x20B ? 112 : -1;
            if (dirBase < 0 || dirBase + 40 > optHdr.Length) return fs.Length;
            uint rvaCount = BitConverter.ToUInt32(optHdr, dirBase - 4);
            if (rvaCount <= 4) return fs.Length;
            uint certOff = BitConverter.ToUInt32(optHdr, dirBase + 4 * 8);
            uint certLen = BitConverter.ToUInt32(optHdr, dirBase + 4 * 8 + 4);
            if (certOff > 0 && certLen > 0 && (long)certOff + certLen <= fs.Length && (long)certOff + certLen >= fs.Length - 16)
                return certOff;
            return fs.Length;
        }

        private static bool HasMarkerAt(FileStream fs, long end, string marker)
        {
            if (end < 8 || end > fs.Length) return false;
            var tail = new byte[8];
            fs.Seek(end - 8, SeekOrigin.Begin);
            return ReadExact(fs, tail, 8) && Encoding.ASCII.GetString(tail) == marker;
        }

        public static bool HasUninstallMarker(string exe)
        {
            if (string.IsNullOrEmpty(exe) || !File.Exists(exe)) return false;
            using (var fs = new FileStream(exe, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                long unsignedEnd = UnsignedEnd(fs);
                if (unsignedEnd < fs.Length && HasMarkerAt(fs, unsignedEnd, UninstallMagic)) return true;
                return HasMarkerAt(fs, fs.Length, UninstallMagic);
            }
        }
        public long ImageLength;   // the program itself (what the uninstaller is made of)
        public long ZipOffset;
        public long ZipLength;
        public Manifest Manifest;

        private static Payload TryOpenAt(FileStream fs, string exe, long end)
        {
            if (end < 24 || end > fs.Length) return null;
            var tail = new byte[24];
            fs.Seek(end - 24, SeekOrigin.Begin);
            if (!ReadExact(fs, tail, 24)) return null;
            if (Encoding.ASCII.GetString(tail, 16, 8) != Magic) return null;
            var manLen = BitConverter.ToInt64(tail, 0);
            var zipLen = BitConverter.ToInt64(tail, 8);
            if (manLen <= 0 || manLen > 1024 * 1024 || zipLen <= 0) return null;
            if (manLen > end - 24 || zipLen > end - 24 - manLen) return null;
            var manOff = end - 24 - manLen;
            var zipOff = manOff - zipLen;
            if (zipOff <= 0) return null;
            var buf = new byte[manLen];
            fs.Seek(manOff, SeekOrigin.Begin);
            if (!ReadExact(fs, buf, (int)manLen)) return null;
            var d = (System.Collections.Generic.Dictionary<string, object>)
                new JavaScriptSerializer().DeserializeObject(Encoding.UTF8.GetString(buf));
            return new Payload
            {
                ExePath = exe, ImageLength = zipOff, ZipOffset = zipOff, ZipLength = zipLen,
                Manifest = new Manifest
                {
                    Version = d["version"] as string,
                    Sha256 = d["sha256"] as string,
                    UnpackedMb = Convert.ToInt64(d["unpacked_mb"]),
                },
            };
        }

        public static Payload Open(string exe)
        {
            using (var fs = new FileStream(exe, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                long unsignedEnd = UnsignedEnd(fs);
                if (unsignedEnd < fs.Length)
                {
                    var signed = TryOpenAt(fs, exe, unsignedEnd);
                    if (signed != null) return signed;
                }
                return TryOpenAt(fs, exe, fs.Length);
            }
        }

        public Stream OpenZip() => new SubStream(new FileStream(ExePath, FileMode.Open, FileAccess.Read, FileShare.Read), ZipOffset, ZipLength);
    }

    /// <summary>A read-only, seekable window [offset, offset+length) onto another stream.</summary>
    internal sealed class SubStream : Stream
    {
        private readonly Stream _inner;
        private readonly long _offset, _length;
        private long _pos;

        public SubStream(Stream inner, long offset, long length)
        {
            _inner = inner; _offset = offset; _length = length;
            _inner.Seek(offset, SeekOrigin.Begin);
        }

        public override bool CanRead => true;
        public override bool CanSeek => true;
        public override bool CanWrite => false;
        public override long Length => _length;
        public override long Position { get => _pos; set => Seek(value, SeekOrigin.Begin); }

        public override int Read(byte[] buffer, int offset, int count)
        {
            var left = _length - _pos;
            if (left <= 0) return 0;
            if (count > left) count = (int)left;
            var target = _offset + _pos;
            if (_inner.Position != target) _inner.Seek(target, SeekOrigin.Begin);
            var n = _inner.Read(buffer, offset, count);
            _pos += n;
            return n;
        }

        public override long Seek(long offset, SeekOrigin origin)
        {
            var p = origin == SeekOrigin.Begin ? offset : origin == SeekOrigin.Current ? _pos + offset : _length + offset;
            if (p < 0) throw new IOException("seek before start");
            _pos = p;
            return _pos;
        }

        public override void Flush() { }
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
        protected override void Dispose(bool disposing) { if (disposing) _inner.Dispose(); base.Dispose(disposing); }
    }
}
