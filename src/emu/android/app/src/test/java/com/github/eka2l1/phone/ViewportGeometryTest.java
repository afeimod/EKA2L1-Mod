package com.github.eka2l1.phone;

import org.junit.Test;
import static org.junit.Assert.*;

public class ViewportGeometryTest {
    private static final float EPS=.00001f;
    private final ViewportGeometry.Rect start=new ViewportGeometry.Rect(.2f,.2f,.8f,.8f);
    private static void rect(ViewportGeometry.Rect r,float l,float t,float right,float bottom){
        assertNotNull(r);assertEquals(l,r.left,EPS);assertEquals(t,r.top,EPS);
        assertEquals(right,r.right,EPS);assertEquals(bottom,r.bottom,EPS);
    }
    @Test public void movingKeepsSizeAtBoundary(){rect(ViewportGeometry.move(start,-2,2,.12f,.12f),0,.4f,.6f,1);}
    @Test public void leftBoundaryPreservesOppositeEdge(){rect(ViewportGeometry.resize(start,-.5f,0,true,false,false,false,.12f,.12f),0,.2f,.8f,.8f);}
    @Test public void rightBoundaryPreservesOppositeEdge(){rect(ViewportGeometry.resize(start,.5f,0,false,false,true,false,.12f,.12f),.2f,.2f,1,.8f);}
    @Test public void topStretchPreservesWidth(){rect(ViewportGeometry.resize(start,0,-.5f,false,true,false,false,.12f,.12f),.2f,0,.8f,.8f);}
    @Test public void bottomStretchPreservesWidth(){rect(ViewportGeometry.resize(start,0,.5f,false,false,false,true,.12f,.12f),.2f,.2f,.8f,1);}
    @Test public void cornersResizeBothAxes(){rect(ViewportGeometry.resize(start,-.1f,-.15f,true,true,false,false,.12f,.12f),.1f,.05f,.8f,.8f);}
    @Test public void crossedEdgesStopAtMinimum(){rect(ViewportGeometry.resize(start,2,2,true,true,false,false,.12f,.12f),.68f,.68f,.8f,.8f);}
    @Test public void nonFiniteCoordinatesRejected(){assertNull(ViewportGeometry.clamp(new ViewportGeometry.Rect(Float.NaN,0,1,1),.12f,.12f));assertNull(ViewportGeometry.move(null,0,0,.12f,.12f));}
    @Test public void invalidDeltasDoNotMove(){rect(ViewportGeometry.resize(start,Float.POSITIVE_INFINITY,1,true,true,false,false,.12f,.12f),.2f,.2f,.8f,.8f);}
    @Test public void invalidMinimaUseDefaults(){rect(ViewportGeometry.resize(start,2,2,true,true,false,false,Float.NaN,Float.NEGATIVE_INFINITY),.68f,.68f,.8f,.8f);}
    @Test public void fittingAccountsForHostAspect(){
        float hostAspect=9f/16f,gameAspect=3f/4f;
        ViewportGeometry.Rect r=ViewportGeometry.fitInside(gameAspect/hostAspect,.86f);
        assertEquals(gameAspect,r.width()*hostAspect/r.height(),EPS);
    }
    @Test public void loadingOutOfBoundsKeepsRectangleInsideHost(){rect(ViewportGeometry.clamp(new ViewportGeometry.Rect(-1,-1,2,2),.12f,.12f),0,0,1,1);}
}
