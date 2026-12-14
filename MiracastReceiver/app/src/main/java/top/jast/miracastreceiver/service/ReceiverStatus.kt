package top.jast.miracastreceiver.service

/** Service availability is distinct from SDK readiness and actual sender discovery. */
object ReceiverStatus {
    enum class Service { STARTING, WAITING_NETWORK, RUNNING, STOPPED }
    @Volatile var service = Service.STOPPED
        internal set
}
