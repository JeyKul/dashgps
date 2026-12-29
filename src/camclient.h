// Talks to a Novatek dashcam over its Wi-Fi access point. See docs/WIFI.md.
#pragma once

#include "gpsparser.h"

#include <QDateTime>
#include <QList>
#include <QMap>
#include <QObject>
#include <QPair>
#include <QPointer>
#include <QString>
#include <QUrl>

#include <functional>

class QNetworkAccessManager;
class QNetworkReply;
class QTcpSocket;
class QTimer;

// Answer of one command: <Function><Cmd/><Status/><Value/><String/></Function>,
// or a <LIST> document (file list, menu, SSID) kept as raw XML.
struct CamReply {
    bool ok = false;           // HTTP worked and Status >= 0
    int status = -1;
    QString value, string;
    QByteArray xml;
    QString error;             // human readable, when !ok
};

struct CamFile {
    QString name, path;        // path as URL path: /CARDV/Movie_F/X.MP4
    qint64 size = 0;           // approximate (the listing rounds to 0.01 MB)
    QDateTime time;
    bool rear = false, locked = false;
};

struct CamMenuItem {
    int cmd = 0;
    QString name;
    QList<QPair<int, QString>> options;  // index, label
};

struct FirmwareInfo {
    QString model, sp, deviceId, firmware, otaVersion;
    QString targetName;        // file name the camera expects, e.g. FW96580A.bin
    QString targetDir;         // URL path to upload to, e.g. /CARDV/
};

struct FirmwareOffer {
    int status = -1;           // 0 = up to date, 1 = update available (vendor server)
    QString url, md5, desc, version;
    qint64 size = 0;
    QString error;
};

struct LiveGps {
    QDateTime time;            // camera clock (UTC as sent)
    bool fix = false;
    double lat = 0, lon = 0, speedKmh = 0, course = 0, altitude = 0;
    int satellites = 0;
    double gx = 0, gy = 0, gz = 0;
};

class CamClient : public QObject {
    Q_OBJECT
public:
    explicit CamClient(QObject *parent = nullptr);
    ~CamClient() override;

    static constexpr const char *kDefaultHost = "192.168.1.254";

    QString host() const { return m_host; }
    bool isConnected() const { return m_connected; }
    QUrl fileUrl(const QString &path) const;
    QUrl liveUrl() const { return m_liveUrl; }

    // Tries the camera once; connected() / connectFailed() follow.
    void connectTo(const QString &host = QString::fromLatin1(kDefaultHost));
    void disconnectFromCam();

    using Callback = std::function<void(const CamReply &)>;
    // Plain GET of a path on the camera's web server (queued like commands).
    void get(const QString &path, Callback cb);
    void command(int cmd, const QMap<QString, QString> &args = {}, Callback cb = {});

    void fetchFiles(std::function<void(bool ok, const QList<CamFile> &)> cb);
    void fetchMenu(std::function<void(bool ok, const QList<CamMenuItem> &)> cb);
    void fetchStatus(std::function<void(bool ok, const QMap<int, int> &)> cb);

    // Changes a setting the way the official app does: stops recording if
    // needed, sets, saves, and starts recording again.
    void setSetting(int cmd, int value, Callback cb);
    void setRecording(bool on, Callback cb = {});
    void syncTime(Callback cb);

    // Firmware update (same flow as the official app, see docs/WIFI.md):
    // ask the camera what it is, ask the vendor server for an update,
    // upload the .bin to the path the camera names, then start it.
    void fetchFirmwareInfo(std::function<void(bool ok, const FirmwareInfo &)> cb);
    void checkFirmwareOnline(const FirmwareInfo &info, std::function<void(const FirmwareOffer &)> cb);
    QNetworkReply *downloadFirmware(const QUrl &url);
    QNetworkReply *uploadFirmware(const FirmwareInfo &info, const QByteArray &data);
    void startFirmwareUpdate(Callback cb);

    // Reads the GPS track of a clip on the camera with HTTP range requests.
    // Blocking; call from a worker thread.
    static dashgps::Track fetchTrack(const QUrl &url, std::string *error = nullptr);

    // Parses the web server's HTML folder listing (exposed for tests).
    static QList<CamFile> parseListing(const QString &html, const QString &dir);
    // Parses one 8002 string (exposed for tests).
    static bool parseLiveGps(const QString &s, LiveGps &out);

signals:
    void connected();
    void connectFailed(const QString &reason);
    void disconnected();
    void liveGps(const LiveGps &g);
    void recordingChanged(bool on);
    void eventReceived(int cmd, int status);
    void listingProgress(int filesSoFar, const QString &folder);

private:
    struct Pending { QUrl url; int timeout; Callback cb; int tries; bool raw; };
    void pump();
    void heartbeat();
    void lost();
    void startEvents();
    void eventData();

    QNetworkAccessManager *m_net;
    QTcpSocket *m_events = nullptr;
    QTimer *m_heartbeat, *m_reconnect;
    QString m_host = QString::fromLatin1(kDefaultHost);
    QUrl m_liveUrl;
    QByteArray m_eventBuf;
    QList<Pending> m_queue;   // the cam's web server copes with one request at a time
    bool m_busy = false;
    bool m_connected = false;
    int m_missedBeats = 0;
};
