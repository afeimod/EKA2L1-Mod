package javax.microedition.lcdui.keyboard;

/** Pure geometry helpers for the virtual controls and regression tests. */
final class VirtualControlGeometry {
	static final int CENTER = -1;

	private VirtualControlGeometry() {
	}

	static int directionFromDelta(float dx, float dy, float deadZone) {
		if (!isFinite(dx) || !isFinite(dy) || !isFinite(deadZone)
				|| dx * dx + dy * dy <= Math.max(0f, deadZone) * Math.max(0f, deadZone)) {
			return CENTER;
		}
		double degrees = Math.toDegrees(Math.atan2(dy, dx));
		int eastClockwise = ((int) Math.floor((degrees + 22.5d) / 45d) + 8) % 8;
		return (eastClockwise + 2) % 8;
	}

	static float clamp(float value, float min, float max) {
		if (!isFinite(value) || !isFinite(min) || !isFinite(max)) {
			return min;
		}
		if (max < min) {
			return min;
		}
		return Math.max(min, Math.min(max, value));
	}

	static float clampScale(float scale, float baseSize, float minSize, float maxSize) {
		if (!(baseSize > 0f) || !isFinite(scale)) {
			return 1f;
		}
		float minimum = Math.max(0.01f, minSize / baseSize);
		float maximum = Math.max(minimum, maxSize / baseSize);
		return clamp(scale, minimum, maximum);
	}

	static float clampPosition(float position, float extent, float screenExtent) {
		return clampPosition(position, extent, 0f, screenExtent);
	}

	static float clampPosition(float position, float extent, float min, float max) {
		if (!isFinite(position) || !isFinite(extent) || !isFinite(min) || !isFinite(max)) {
			return min;
		}
		float available = Math.max(min, max - Math.max(0f, extent));
		return clamp(position, min, available);
	}

	static float clampGroupScale(float factor, float minimumFactor,
			float width, float height, float screenWidth, float screenHeight) {
		float maxFactor = Math.min(screenWidth / Math.max(1f, width),
				screenHeight / Math.max(1f, height));
		return clamp(factor, minimumFactor, Math.max(minimumFactor, maxFactor));
	}

    /** Find a nearby non-overlapping position, including narrow edge slots. */
    static float[] findFreePosition(float left,float top,float width,float height,
            float screenWidth,float screenHeight,float[][] obstacles) {
        if(!isFinite(width)||!isFinite(height)||!isFinite(screenWidth)||!isFinite(screenHeight)
                ||width<=0||height<=0||screenWidth<width||screenHeight<height)return null;
        float[] xs=new float[35+obstacles.length*2],ys=new float[35+obstacles.length*2];
        xs[0]=clampPosition(left,width,screenWidth);ys[0]=clampPosition(top,height,screenHeight);
        int nx=1,ny=1;
        for(int i=0;i<=32;i++){xs[nx++]=(screenWidth-width)*i/32f;ys[ny++]=(screenHeight-height)*i/32f;}
        for(float[] box:obstacles){
            xs[nx++]=clampPosition(box[0]-width,width,screenWidth);xs[nx++]=clampPosition(box[2],width,screenWidth);
            ys[ny++]=clampPosition(box[1]-height,height,screenHeight);ys[ny++]=clampPosition(box[3],height,screenHeight);
        }
        float best=Float.POSITIVE_INFINITY;float[] result=null;
        for(int ix=0;ix<nx;ix++)for(int iy=0;iy<ny;iy++){
            float x=xs[ix],y=ys[iy];boolean blocked=false;
            for(float[] box:obstacles)if(x<box[2]&&x+width>box[0]&&y<box[3]&&y+height>box[1]){blocked=true;break;}
            float distance=(x-left)*(x-left)+(y-top)*(y-top);
            if(!blocked&&distance<best){best=distance;result=new float[]{x,y};}
        }
        return result;
    }

	private static boolean isFinite(float value) {
		return !Float.isNaN(value) && !Float.isInfinite(value);
	}
}
