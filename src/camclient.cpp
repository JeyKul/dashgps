#include "camclient.h"

#include <QEventLoop>
#include <QHttpMultiPart>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QLocale>
#include <QUuid>
#include <QHash>
#include <QNetworkAccessManager>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QRegularExpression>
#include <QTcpSocket>
#include <QThread>
#include <QTimer>
#include <QUrlQuery>
#include <QXmlStreamReader>

#include <algorithm>
#include <cstring>
#include <memory>

namespace {

const int kTimeoutMs = 6000;
const int kHeartbeatMs = 3000;
const int kEventPort = 3333;

// Parse <Function> answers. Only the first Cmd/Status/Value/String count.
CamReply parseFunction(const QByteArray &xml) {
    CamReply r;
    r.xml = xml;
    QXmlStreamReader x(xml);
    bool haveStatus = false;
    while (!x.atEnd()) {
        if (x.readNext() != QXmlStreamReader::StartElement) continue;
        auto n = x.name();
        if (n == QLatin1String("Status") && !haveStatus) { r.status = x.readElementText().toInt(); haveStatus = true; }
        else if (n.compare(QLatin1String("Value"), Qt::CaseInsensitive) == 0 && r.value.isEmpty()) r.value = x.readElementText();
        else if (n == QLatin1String("String") && r.string.isEmpty()) r.string = x.readElementText();
    }
    if (!haveStatus) r.status = 0;  // <LIST> answers have no Status
    r.ok = r.status >= 0;
    if (!r.ok) r.error = r.status == -256 ? QObject::tr("The camera does not support this.")
                                          : QObject::tr("The camera refused (code %1).").arg(r.status);
    return r;
}

// Blocking HTTP range reader with a small block cache.
class HttpRangeReader : public dashgps::Reader {
public:
    explicit HttpRangeReader(const QUrl &url) : m_url(url) {}
    // Fetches the first block; the exact size comes from its Content-Range.
    bool open() { m_size = kBlock; return block(0) && m_size > 0; }
    uint64_t size() const override { return m_size; }
    bool read(uint64_t off, void *buf, size_t n) override {
        auto *out = static_cast<uint8_t *>(buf);
        while (n) {
            uint64_t blk = off / kBlock;
            const QByteArray *b = block(blk);
            if (!b) return false;
            size_t inBlk = size_t(off - blk * kBlock);
            if (inBlk >= size_t(b->size())) return false;
            size_t take = qMin(n, size_t(b->size()) - inBlk);
            std::memcpy(out, b->constData() + inBlk, take);
            out += take; off += take; n -= take;
        }
        return true;
    }

private:
    static constexpr uint64_t kBlock = 4096;
    const QByteArray *block(uint64_t blk) {
        auto it = m_cache.constFind(blk);
        if (it != m_cache.constEnd()) return &*it;
        if (m_failures > 8) return nullptr;
        uint64_t from = blk * kBlock, to = qMin(m_size, from + kBlock) - 1;
        QNetworkRequest req(m_url);
        req.setRawHeader("Range", QStringLiteral("bytes=%1-%2").arg(from).arg(to).toLatin1());
        req.setTransferTimeout(kTimeoutMs);
        QNetworkReply *r = m_net.get(req);
        QEventLoop loop;
        QObject::connect(r, &QNetworkReply::finished, &loop, &QEventLoop::quit);
        loop.exec();
        QByteArray data = r->readAll();
        bool partial = r->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() == 206;
        bool ok = r->error() == QNetworkReply::NoError && partial && !data.isEmpty();
        bool closed = r->error() == QNetworkReply::RemoteHostClosedError;
        r->deleteLater();
        if (!ok) {
            if (closed && ++m_failures <= 8) { QThread::msleep(100); return block(blk); }
            m_failures = 99;
            return nullptr;
        }
        // "bytes 0-4095/161480704"
        QByteArray range = r->rawHeader("Content-Range");
        int slash = range.lastIndexOf('/');
        if (slash > 0) m_size = range.mid(slash + 1).toULongLong();
        if (m_cache.size() > 256) m_cache.clear();
        return &*m_cache.insert(blk, data);
    }

    QNetworkAccessManager m_net;
    QUrl m_url;
    uint64_t m_size = 0;
    QHash<uint64_t, QByteArray> m_cache;
    int m_failures = 0;
};

} // namespace

CamClient::CamClient(QObject *parent)
    : QObject(parent), m_net(new QNetworkAccessManager(this)),
      m_heartbeat(new QTimer(this)), m_reconnect(new QTimer(this)) {
    m_heartbeat->setInterval(kHeartbeatMs);
    connect(m_heartbeat, &QTimer::timeout, this, &CamClient::heartbeat);
    m_reconnect->setInterval(4000);
    connect(m_reconnect, &QTimer::timeout, this, [this] { connectTo(m_host); });
}

CamClient::~CamClient() = default;

QUrl CamClient::fileUrl(const QString &path) const {
    QUrl u;
    u.setScheme(QStringLiteral("http"));
    u.setHost(m_host);
    u.setPath(path);
    return u;
}

void CamClient::get(const QString &path, Callback cb) {
    m_queue.append({fileUrl(path), 60000, std::move(cb), 0, true});
    pump();
}

void CamClient::command(int cmd, const QMap<QString, QString> &args, Callback cb) {
    QUrl u = fileUrl(QStringLiteral("/"));
    QUrlQuery q;
    q.addQueryItem(QStringLiteral("custom"), QStringLiteral("1"));
    q.addQueryItem(QStringLiteral("cmd"), QString::number(cmd));
    for (auto it = args.begin(); it != args.end(); ++it) q.addQueryItem(it.key(), it.value());
    u.setQuery(q);
    // the file list of a full card takes a while
    m_queue.append({u, cmd == 3015 ? 30000 : kTimeoutMs, std::move(cb), 0, false});
    pump();
}

void CamClient::pump() {
    if (m_busy || m_queue.isEmpty()) return;
    m_busy = true;
    Pending p = m_queue.takeFirst();
    QNetworkRequest req(p.url);
    req.setTransferTimeout(p.timeout);
    QNetworkReply *r = m_net->get(req);
    auto body = std::make_shared<QByteArray>();
    auto done = std::make_shared<bool>(false);
    auto finish = [this, r, p, body, done]() mutable {
        if (*done) return;
        *done = true;
        r->deleteLater();
        m_busy = false;
        // it sometimes drops a connection while busy with another client; try again
        if (r->error() == QNetworkReply::RemoteHostClosedError && body->isEmpty() && p.tries < 2) {
            ++p.tries;
            m_queue.prepend(p);
            QTimer::singleShot(150, this, &CamClient::pump);
            return;
        }
        CamReply rep;
        if (body->isEmpty() && r->error() != QNetworkReply::NoError) {
            rep.error = tr("No answer from the camera (%1).").arg(r->errorString());
        } else if (p.raw) {
            rep.ok = true;
            rep.status = 0;
            rep.xml = *body;
        } else {
            rep = parseFunction(*body);
        }
        if (p.cb) p.cb(rep);
        pump();
    };
    // Some answers (the file list) come without Content-Length and the cam
    // keeps the connection open afterwards, so the closing tag ends the reply.
    connect(r, &QNetworkReply::readyRead, this, [r, body, finish]() mutable {
        *body += r->readAll();
        QByteArray tail = body->right(32).trimmed();
        if (tail.endsWith("</LIST>") || tail.endsWith("</Function>") || tail.endsWith("</html>")) {
            finish();
            r->abort();
        }
    });
    connect(r, &QNetworkReply::finished, this, [r, body, finish]() mutable {
        *body += r->readAll();
        finish();
    });
}

void CamClient::connectTo(const QString &host) {
    m_host = host;
    // 2019 answers with the live view URLs and doubles as "is this a Novatek cam?"
    command(2019, {}, [this](const CamReply &r) {
        if (!r.ok || !r.xml.contains("LiveViewLink")) {
            if (!m_reconnect->isActive()) emit connectFailed(r.ok ? tr("This does not look like a supported dashcam.") : r.error);
            return;
        }
        QXmlStreamReader x(r.xml);
        m_liveUrl = QUrl(QStringLiteral("http://%1:8192").arg(m_host));
        while (!x.atEnd())
            if (x.readNext() == QXmlStreamReader::StartElement && x.name() == QLatin1String("MovieLiveViewLink"))
                m_liveUrl = QUrl(x.readElementText().trimmed());
        m_reconnect->stop();
        m_connected = true;
        m_missedBeats = 0;
        m_heartbeat->start();
        startEvents();
        emit connected();
    });
}

void CamClient::disconnectFromCam() {
    m_reconnect->stop();
    m_heartbeat->stop();
    if (m_events) { m_events->abort(); m_events->deleteLater(); m_events = nullptr; }
    if (m_connected) { m_connected = false; emit disconnected(); }
}

void CamClient::heartbeat() {
    command(3016, {}, [this](const CamReply &r) {
        if (r.ok) { m_missedBeats = 0; return; }
        if (++m_missedBeats >= 3) lost();
    });
}

void CamClient::lost() {
    disconnectFromCam();
    m_reconnect->start();  // comes back by itself when the cam is in range again
}

void CamClient::startEvents() {
    if (m_events) m_events->deleteLater();
    m_events = new QTcpSocket(this);
    m_eventBuf.clear();
    connect(m_events, &QTcpSocket::readyRead, this, &CamClient::eventData);
    m_events->connectToHost(m_host, kEventPort);
}

void CamClient::eventData() {
    m_eventBuf += m_events->readAll();
    static const QByteArray end("</Function>");
    int e;
    while ((e = m_eventBuf.indexOf(end)) >= 0) {
        QByteArray doc = m_eventBuf.left(e + end.size());
        m_eventBuf.remove(0, e + end.size());
        int s = doc.indexOf("<?xml");
        if (s > 0) doc.remove(0, s);
        CamReply r = parseFunction(doc);
        QRegularExpression cmdRe(QStringLiteral("<Cmd>(\\d+)</Cmd>"));
        auto m = cmdRe.match(QString::fromUtf8(doc));
        if (!m.hasMatch()) continue;
        int cmd = m.captured(1).toInt();
        if (cmd == 8002) {
            LiveGps g;
            if (parseLiveGps(r.string, g)) emit liveGps(g);
        } else {
            if (cmd == 3020 && (r.status == 1 || r.status == 2)) emit recordingChanged(r.status == 1);
            emit eventReceived(cmd, r.status);
        }
    }
    if (m_eventBuf.size() > 65536) m_eventBuf.clear();
}

bool CamClient::parseLiveGps(const QString &s, LiveGps &g) {
    QStringList f = s.split(QLatin1Char(' '), Qt::SkipEmptyParts);
    if (f.size() < 12) return false;
    g.time = QDateTime::fromString(f[0] + QLatin1Char(' ') + f[1], QStringLiteral("yyyy/MM/dd HH:mm:ss"));
    auto coord = [](const QString &v, QChar neg, double &out) {
        int c = v.indexOf(QLatin1Char(':'));
        if (c < 1) return false;
        bool ok = false;
        double d = v.mid(c + 1).toDouble(&ok);
        if (!ok) return false;
        out = v.at(0).toUpper() == neg ? -d : d;
        return true;
    };
    g.fix = coord(f[2], QLatin1Char('S'), g.lat) && coord(f[3], QLatin1Char('W'), g.lon) && (g.lat != 0 || g.lon != 0);
    double v = f[4].toDouble();
    QString unit = f[5].toLower();
    g.speedKmh = unit == QLatin1String("mph") ? v * 1.609344 : unit == QLatin1String("nm/h") ? v * 1.852 : v;
    g.course = f[6].toDouble();
    g.altitude = f[7].toDouble();
    g.satellites = f[8].toInt();
    auto axis = [](const QString &v) { return v.mid(v.indexOf(QLatin1Char(':')) + 1).toDouble(); };
    g.gx = axis(f[9]); g.gy = axis(f[10]); g.gz = axis(f[11]);
    return true;
}

// The XML file list (3015) of a full card takes minutes (about 6 KB/s), the
// web server's folder listing about 13 s per 2500 files, so use that.
void CamClient::fetchFiles(std::function<void(bool, const QList<CamFile> &)> cb) {
    get(QStringLiteral("/CARDV/"), [this, cb](const CamReply &r) {
        if (!r.ok) { cb(false, {}); return; }
        QStringList folders;
        QRegularExpression dirRe(QStringLiteral("<a href=\"(/CARDV/[^\"?]+)\"><b>[^<]*</b></a><td align=center><i>folder"));
        for (auto it = dirRe.globalMatch(QString::fromUtf8(r.xml)); it.hasNext();) folders << it.next().captured(1);
        auto all = std::make_shared<QList<CamFile>>();
        auto next = std::make_shared<std::function<void()>>();
        *next = [this, cb, all, folders, next]() mutable {
            if (folders.isEmpty()) {
                std::sort(all->begin(), all->end(), [](const CamFile &a, const CamFile &b) { return a.name < b.name; });
                cb(true, *all);
                *next = nullptr;  // break the cycle
                return;
            }
            QString dir = folders.takeFirst();
            emit listingProgress(int(all->size()), dir.section(QLatin1Char('/'), -1));
            get(dir + QLatin1Char('/'), [all, dir, next](const CamReply &r) {
                if (r.ok) all->append(parseListing(QString::fromUtf8(r.xml), dir));
                (*next)();
            });
        };
        (*next)();
    });
}

QList<CamFile> CamClient::parseListing(const QString &html, const QString &dir) {
    QList<CamFile> out;
    QRegularExpression rowRe(QStringLiteral(
        "<a href=\"([^\"?]+)\"><b>([^<]+)</b></a><td align=right>\\s*([0-9.]+)\\s*([KMG]?B)<td align=right>([0-9/: ]+)"));
    bool rearDir = dir.endsWith(QLatin1String("_R"), Qt::CaseInsensitive);
    QString up = dir.toUpper();
    bool lockedDir = up.contains(QLatin1String("EMR")) || up.contains(QLatin1String("LOCK")) || up.endsWith(QLatin1String("/RO"));
    for (auto it = rowRe.globalMatch(html); it.hasNext();) {
        auto m = it.next();
        CamFile f;
        f.path = m.captured(1);
        f.name = m.captured(2);
        double v = m.captured(3).toDouble();
        QString u = m.captured(4);
        f.size = qint64(v * (u == QLatin1String("GB") ? 1 << 30 : u == QLatin1String("MB") ? 1 << 20 : u == QLatin1String("KB") ? 1 << 10 : 1));
        f.time = QDateTime::fromString(m.captured(5).trimmed(), QStringLiteral("yyyy/MM/dd HH:mm:ss"));
        QString base = f.name.section(QLatin1Char('.'), 0, 0);
        f.rear = rearDir || base.endsWith(QLatin1Char('R'));
        f.locked = lockedDir;
        out.append(f);
    }
    return out;
}

void CamClient::fetchMenu(std::function<void(bool, const QList<CamMenuItem> &)> cb) {
    command(3031, {{QStringLiteral("str"), QStringLiteral("all")}}, [cb](const CamReply &r) {
        QList<CamMenuItem> items;
        if (!r.ok) { cb(false, items); return; }
        QXmlStreamReader x(r.xml);
        CamMenuItem it;
        int idx = -1;
        while (!x.atEnd()) {
            auto t = x.readNext();
            if (t == QXmlStreamReader::StartElement) {
                auto n = x.name();
                if (n == QLatin1String("Item")) it = CamMenuItem();
                else if (n == QLatin1String("Cmd")) it.cmd = x.readElementText().toInt();
                else if (n == QLatin1String("Name")) it.name = x.readElementText();
                else if (n == QLatin1String("Index")) idx = x.readElementText().toInt();
                else if (n == QLatin1String("Id")) it.options.append({idx, x.readElementText()});
            } else if (t == QXmlStreamReader::EndElement && x.name() == QLatin1String("Item") && it.cmd) {
                items.append(it);
            }
        }
        cb(true, items);
    });
}

void CamClient::fetchStatus(std::function<void(bool, const QMap<int, int> &)> cb) {
    command(3014, {}, [cb](const CamReply &r) {
        QMap<int, int> st;
        if (!r.ok) { cb(false, st); return; }
        QXmlStreamReader x(r.xml);
        int cmd = 0;
        while (!x.atEnd()) {
            if (x.readNext() != QXmlStreamReader::StartElement) continue;
            if (x.name() == QLatin1String("Cmd")) cmd = x.readElementText().toInt();
            else if (x.name() == QLatin1String("Status") && cmd) { st.insert(cmd, x.readElementText().toInt()); cmd = 0; }
        }
        cb(true, st);
    });
}

void CamClient::setRecording(bool on, Callback cb) {
    command(2001, {{QStringLiteral("par"), on ? QStringLiteral("1") : QStringLiteral("0")}}, [this, on, cb](const CamReply &r) {
        if (r.ok) emit recordingChanged(on);
        if (cb) cb(r);
    });
}

void CamClient::setSetting(int cmd, int value, Callback cb) {
    fetchStatus([this, cmd, value, cb](bool ok, const QMap<int, int> &st) {
        bool wasRecording = ok && st.value(2001) == 1;
        auto apply = [this, cmd, value, cb, wasRecording] {
            command(cmd, {{QStringLiteral("par"), QString::number(value)}}, [this, cb, wasRecording](const CamReply &r) {
                auto finish = [this, cb, r, wasRecording] {
                    if (wasRecording) setRecording(true, [cb, r](const CamReply &) { if (cb) cb(r); });
                    else if (cb) cb(r);
                };
                if (r.ok) command(3021, {}, [finish](const CamReply &) { finish(); });
                else finish();
            });
        };
        if (wasRecording) setRecording(false, [apply](const CamReply &) { apply(); });
        else apply();
    });
}

void CamClient::syncTime(Callback cb) {
    QDateTime now = QDateTime::currentDateTime();
    command(3005, {{QStringLiteral("str"), now.toString(QStringLiteral("yyyy-MM-dd"))}}, [this, now, cb](const CamReply &r) {
        if (!r.ok) { if (cb) cb(r); return; }
        command(3006, {{QStringLiteral("str"), now.toString(QStringLiteral("HH:mm:ss"))}}, cb);
    });
}

void CamClient::fetchFirmwareInfo(std::function<void(bool, const FirmwareInfo &)> cb) {
    auto info = std::make_shared<FirmwareInfo>();
    // 9090: "F7N Touch@TANLINK@YOUQING" = model @ brand @ sp
    command(9090, {}, [this, info, cb](const CamReply &r) {
        QStringList parts = r.string.split(QLatin1Char('@'));
        info->model = parts.value(0);
        info->sp = parts.value(2);
        command(9091, {}, [this, info, cb](const CamReply &r) {
            info->deviceId = r.string;
            command(9096, {}, [this, info, cb](const CamReply &r) {
                info->otaVersion = r.string;
                command(3012, {}, [this, info, cb](const CamReply &r) {
                    info->firmware = r.string;
                    // 3026: where the camera looks for the firmware file
                    command(3026, {}, [info, cb](const CamReply &r) {
                        QUrl u(r.string.trimmed());
                        QString path = u.isValid() && !u.path().isEmpty() ? u.path() : r.string.trimmed();
                        int slash = path.lastIndexOf(QLatin1Char('/'));
                        if (r.ok && slash >= 0 && path.endsWith(QLatin1String(".bin"), Qt::CaseInsensitive)) {
                            info->targetDir = path.left(slash + 1);
                            info->targetName = path.mid(slash + 1);
                        }
                        cb(!info->model.isEmpty() && !info->targetName.isEmpty(), *info);
                    });
                });
            });
        });
    });
}

namespace {
// The official app's API: anonymous guest token, then checkOtaV2.
const char *kVendorApi = "https://apigw.redtigercam.com/";

QNetworkRequest vendorRequest(const QString &path, const QByteArray &token = {}) {
    QNetworkRequest req(QUrl(QString::fromLatin1(kVendorApi) + path));
    req.setHeader(QNetworkRequest::ContentTypeHeader, QByteArrayLiteral("application/json"));
    req.setRawHeader("Country", QLocale().name().section(QLatin1Char('_'), 1).toLatin1());
    req.setRawHeader("Language", QLocale().bcp47Name().toLatin1());
    req.setRawHeader("System-Type", "android");
    req.setRawHeader("X-Basic-Auth", "Basic dGFubGlua19hcHA6QjhBOERCMzBDRUJBNEJCMEIzRkNCMzNDM0VDOTgxMTU=");
    req.setRawHeader("X-App-Brand", "redtiger");
    req.setRawHeader("X-App-Version", "1.19.0");
    if (!token.isEmpty()) req.setRawHeader("Authorization", token);
    req.setTransferTimeout(15000);
    return req;
}
} // namespace

void CamClient::checkFirmwareOnline(const FirmwareInfo &info, std::function<void(const FirmwareOffer &)> cb) {
    // Runs over the computer's internet connection, not the camera's Wi-Fi.
    QJsonObject phone{{QStringLiteral("phoneId"), QUuid::createUuid().toString(QUuid::Id128)}};
    QNetworkReply *r = m_net->post(vendorRequest(QStringLiteral("user/oauth2/getToken")), QJsonDocument(phone).toJson(QJsonDocument::Compact));
    connect(r, &QNetworkReply::finished, this, [this, r, info, cb] {
        r->deleteLater();
        QJsonObject o = QJsonDocument::fromJson(r->readAll()).object();
        QByteArray token = o.value(QStringLiteral("data")).toObject().value(QStringLiteral("accessToken")).toString().toLatin1();
        if (token.isEmpty()) {
            FirmwareOffer f;
            f.error = r->error() != QNetworkReply::NoError ? tr("No connection to the update server (%1).").arg(r->errorString())
                                                           : tr("The update server did not answer as expected.");
            cb(f);
            return;
        }
        QJsonObject dev{{QStringLiteral("deviceId"), info.deviceId}, {QStringLiteral("model"), info.model},
                        {QStringLiteral("otaVersion"), info.otaVersion}, {QStringLiteral("firmwareVersion"), info.firmware},
                        {QStringLiteral("sp"), info.sp}};
        QJsonObject body{{QStringLiteral("data"), QJsonArray{dev}}};
        QNetworkReply *r2 = m_net->post(vendorRequest(QStringLiteral("api/checkOtaV2"), token), QJsonDocument(body).toJson(QJsonDocument::Compact));
        connect(r2, &QNetworkReply::finished, this, [r2, cb] {
            r2->deleteLater();
            FirmwareOffer f;
            QJsonObject o = QJsonDocument::fromJson(r2->readAll()).object();
            QJsonObject item = o.value(QStringLiteral("data")).toObject().value(QStringLiteral("list")).toArray().first().toObject();
            if (r2->error() != QNetworkReply::NoError || item.isEmpty()) {
                f.error = tr("The update server did not answer as expected.");
            } else {
                f.status = item.value(QStringLiteral("status")).toInt(-1);
                f.url = item.value(QStringLiteral("url")).toString();
                f.md5 = item.value(QStringLiteral("md5")).toString().toLower();
                f.desc = item.value(QStringLiteral("desc")).toString();
                f.version = item.value(QStringLiteral("otaversion")).toString();
                if (f.version.isEmpty()) f.version = item.value(QStringLiteral("firmwareVersion")).toString();
                f.size = item.value(QStringLiteral("size")).toVariant().toLongLong();
            }
            cb(f);
        });
    });
}

QNetworkReply *CamClient::downloadFirmware(const QUrl &url) {
    QNetworkRequest req(url);
    req.setTransferTimeout(30000);
    req.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::NoLessSafeRedirectPolicy);
    return m_net->get(req);
}

QNetworkReply *CamClient::uploadFirmware(const FirmwareInfo &info, const QByteArray &data) {
    // Same request as the official app: multipart form, field "file", the
    // camera's expected file name, POSTed to the folder 3026 named.
    auto *multi = new QHttpMultiPart(QHttpMultiPart::FormDataType);
    QHttpPart part;
    part.setHeader(QNetworkRequest::ContentTypeHeader, QByteArrayLiteral("application/octet-stream"));
    part.setHeader(QNetworkRequest::ContentDispositionHeader,
                   QStringLiteral("form-data; name=\"file\"; filename=\"%1\"").arg(info.targetName));
    part.setBody(data);
    multi->append(part);
    QString dir = info.targetDir;
    while (dir.size() > 1 && dir.endsWith(QLatin1Char('/'))) dir.chop(1);
    QNetworkRequest req(fileUrl(dir));
    req.setRawHeader("Connection", "close");
    req.setTransferTimeout(120000);
    QNetworkReply *r = m_net->post(req, multi);
    multi->setParent(r);
    return r;
}

void CamClient::startFirmwareUpdate(Callback cb) {
    command(3013, {}, std::move(cb));
}

dashgps::Track CamClient::fetchTrack(const QUrl &url, std::string *error) {
    HttpRangeReader r(url);
    if (!r.open()) { if (error) *error = "cannot read from the camera"; return dashgps::Track(); }
    return dashgps::parseReader(r, false, error);
}
