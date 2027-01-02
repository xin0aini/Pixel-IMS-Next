package io.github.xin0aini.pixelimsnext;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure decision logic for the "Wi-Fi calling is not supported in this area" failure.
 *
 * That dialer message is Android's WFC_SERVICE_NOT_AVAILABLE_IN_THIS_LOCATION disconnect
 * cause, which the telephony stack produces when the carrier's IMS core answers an
 * outgoing call with SIP 403 "service not allowed in this location". Registration can
 * look perfectly healthy while this happens, so the checks here deliberately look past
 * "IMS registered": Wi-Fi Calling and its roaming half must both be on, the carrier
 * config must allow Wi-Fi Calling at all, and a SIM camped on a foreign network
 * (serving MCC different from its home MCC) is exactly the situation carriers reject
 * by location when roaming Wi-Fi Calling is off or when they geoblock the exit IP.
 */
final class WfcDiagnosis {

    enum Problem {
        WFC_OFF,
        WFC_ROAMING_OFF,
        CARRIER_WFC_UNAVAILABLE,
        /** Registered, but camped abroad: a location rejection is still possible. */
        CAMPED_ABROAD
    }

    private WfcDiagnosis() {
    }

    /**
     * @param wfcKnown        whether the Wi-Fi Calling setting could be read at all
     * @param wfcEnabled      user's Wi-Fi Calling setting
     * @param wfcRoamingKnown whether the roaming Wi-Fi Calling setting could be read
     * @param wfcRoamingEnabled user's roaming Wi-Fi Calling setting
     * @param carrierWfcKnown whether carrier config could be read
     * @param carrierWfcAvailable carrier config allows Wi-Fi Calling
     * @param homeMcc         MCC of the SIM's home network, may be null
     * @param servingOperator MCC+MNC of the network the SIM is camped on, may be null/empty
     * @param networkRoaming  whether the SIM reports roaming
     */
    static List<Problem> diagnose(boolean wfcKnown, boolean wfcEnabled,
                                  boolean wfcRoamingKnown, boolean wfcRoamingEnabled,
                                  boolean carrierWfcKnown, boolean carrierWfcAvailable,
                                  String homeMcc, String servingOperator,
                                  boolean networkRoaming) {
        List<Problem> problems = new ArrayList<>();
        if (carrierWfcKnown && !carrierWfcAvailable) {
            problems.add(Problem.CARRIER_WFC_UNAVAILABLE);
        }
        if (wfcKnown && !wfcEnabled) {
            problems.add(Problem.WFC_OFF);
        }
        if (wfcRoamingKnown && !wfcRoamingEnabled) {
            problems.add(Problem.WFC_ROAMING_OFF);
        }
        if (isCampedAbroad(homeMcc, servingOperator, networkRoaming)) {
            problems.add(Problem.CAMPED_ABROAD);
        }
        return problems;
    }

    /**
     * Which layer an IMS PDN failure sits at, from the signals already in the
     * status dump. Idea from pixel-ims-apn-tuner v1.2.5 (MIT); original code.
     * Registration technology: 0 LTE, 1 Wi-Fi, 2 cross-SIM, 3 NR, 4 3G.
     */
    enum PdnLayer {
        OK_WIFI,
        OK_CELLULAR,
        /** Cellular IMS is up, but the Wi-Fi path never builds its tunnel. */
        CELLULAR_OK_WIFI_REJECTED,
        /** iwlan has no usable underlying network. */
        DATA_NO_NETWORK,
        /** Network is there but the ePDG/IKEv2 tunnel is refused. */
        IWLAN_IKE_REJECTED,
        /** Tunnel is up but SIP registration over it is refused. */
        SIP_IMS_REJECTED,
        /** Camped on cellular, no iwlan info, IMS still not registered. */
        CELLULAR_IMS_REJECTED,
        UNKNOWN
    }

    static PdnLayer classifyPdn(boolean imsRegistered, int imsTech,
                                boolean iwlanKnown, boolean networkConnected,
                                boolean epdgConnected, boolean servingKnown) {
        if (imsRegistered) {
            if (imsTech == 1 || imsTech == 2) return PdnLayer.OK_WIFI;
            if (iwlanKnown && networkConnected && !epdgConnected) {
                return PdnLayer.CELLULAR_OK_WIFI_REJECTED;
            }
            return PdnLayer.OK_CELLULAR;
        }
        if (iwlanKnown) {
            if (!networkConnected) return PdnLayer.DATA_NO_NETWORK;
            return epdgConnected ? PdnLayer.SIP_IMS_REJECTED
                    : PdnLayer.IWLAN_IKE_REJECTED;
        }
        return servingKnown ? PdnLayer.CELLULAR_IMS_REJECTED : PdnLayer.UNKNOWN;
    }

    static boolean pdnOk(PdnLayer layer) {
        return layer == PdnLayer.OK_WIFI || layer == PdnLayer.OK_CELLULAR;
    }

    static boolean isCampedAbroad(String homeMcc, String servingOperator,
                                  boolean networkRoaming) {
        if (networkRoaming) return true;
        if (homeMcc == null || homeMcc.isEmpty()
                || servingOperator == null || servingOperator.length() < 3) {
            return false;
        }
        return !servingOperator.startsWith(homeMcc);
    }
}
