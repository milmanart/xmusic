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
        public string ExePath;
        public long ImageLength;   // the program itself (what the uninstaller is made of)
        public long ZipOffset;
        public long ZipLength;
        public Manifest Manifest;

        public static Payload Open(string exe)
        {
            using (var fs = new FileStream(exe, FileMode.Open, FileAccess.Read, FileShare.Read))
            {
                if (fs.Length < 24) return null;
                var tail = new byte[24];
                fs.Seek(-24, SeekOrigin.End);
                fs.Read(tail, 0, 24);
                if (Encoding.ASCII.GetString(tail, 16, 8) != Magic) return null;
                var manLen = BitConverter.ToInt64(tail, 0);
                var zipLen = BitConverter.ToInt64(tail, 8);
                var manOff = fs.Length - 24 - manLen;
                var zipOff = manOff - zipLen;
                var buf = new byte[manLen];
                fs.Seek(manOff, SeekOrigin.Begin);
                fs.Read(buf, 0, (int)manLen);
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
            _inner.Seek(_offset + _pos, SeekOrigin.Begin);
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
