// Shows an MJPEG-over-HTTP stream (multipart/x-mixed-replace), the live view
// of Novatek dashcams.
#pragma once

#include <QImage>
#include <QUrl>
#include <QWidget>

class QNetworkAccessManager;
class QNetworkReply;
class QTimer;

class MjpegView : public QWidget {
    Q_OBJECT
public:
    explicit MjpegView(QWidget *parent = nullptr);
    void start(const QUrl &url);
    void stop();
    bool isRunning() const { return m_reply; }
    QImage lastFrame() const { return m_frame; }

signals:
    void stalled();  // no frame for a few seconds

protected:
    void paintEvent(QPaintEvent *) override;

private:
    void data();
    void restart();

    QNetworkAccessManager *m_net;
    QNetworkReply *m_reply = nullptr;
    QTimer *m_watchdog;
    QUrl m_url;
    QByteArray m_buf;
    QImage m_frame;
    QString m_message;
};
